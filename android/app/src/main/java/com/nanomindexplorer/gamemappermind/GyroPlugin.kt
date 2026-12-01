package com.nanomindexplorer.gamemappermind

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin

/**
 * UI-facing gyro helper: sensor detection, live preview/test and still-device calibration.
 * It never injects input — real aiming runs in NativeGamepadMapper. The preview uses the SAME
 * GyroProcessor, so the test screen shows exactly what the engine would output.
 * All sensor listeners are removed on pause/destroy so nothing runs in the background.
 */
@CapacitorPlugin(name = "Gyroscope")
class GyroPlugin : Plugin(), SensorEventListener {
    private var sensorManager: SensorManager? = null
    private var gyroSensor: Sensor? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private enum class Mode { IDLE, RAW, PREVIEW, CALIBRATING }
    @Volatile private var mode = Mode.IDLE

    private val calibrationSamples = mutableListOf<FloatArray>()
    private val maxCalibrationSamples = 200
    private val calibrationTargetSamples = 100
    private val calibrationTimeoutMs = 6000L
    private val calibrationTimeout = Runnable { finishCalibration(timedOut = true) }

    @Volatile private var biasX = 0f
    @Volatile private var biasY = 0f
    @Volatile private var biasZ = 0f

    private val processor = GyroProcessor()
    private var lastPreviewEmitNanos = 0L
    private val previewIntervalNanos = 33_000_000L // ~30 Hz to the WebView

    override fun load() {
        super.load()
        sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    }

    @PluginMethod
    fun getSensorInfo(call: PluginCall) {
        val sm = sensorManager
        val gyro = gyroSensor
        val ret = JSObject()
        ret.put("gyroscope", gyro != null)
        if (gyro != null) {
            ret.put("name", gyro.name)
            ret.put("vendor", gyro.vendor)
            ret.put("maxRange", gyro.maximumRange.toDouble())
            ret.put("resolution", gyro.resolution.toDouble())
            ret.put("minDelayUs", gyro.minDelay)
            ret.put("powerMa", gyro.power.toDouble())
        }
        // Reported for information only: aiming currently uses the gyroscope sensor.
        ret.put("gameRotationVector", sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null)
        ret.put("rotationVector", sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null)
        ret.put("usableForAiming", gyro != null)
        call.resolve(ret)
    }

    private fun register(): Boolean {
        val sm = sensorManager ?: return false
        val s = gyroSensor ?: return false
        return sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun unregister() {
        sensorManager?.unregisterListener(this)
        mode = Mode.IDLE
    }

    /** Raw (bias-corrected) stream, kept for backward compatibility. */
    @PluginMethod
    fun startListening(call: PluginCall) {
        if (gyroSensor == null) { call.reject("Gyroscope not available"); return }
        unregister()
        mode = Mode.RAW
        if (!register()) { mode = Mode.IDLE; call.reject("Could not register gyroscope listener"); return }
        call.resolve()
    }

    @PluginMethod
    fun stopListening(call: PluginCall) {
        stopAll()
        call.resolve()
    }

    /** Live preview: runs the real GyroProcessor with the profile's gyro config. */
    @PluginMethod
    fun startPreview(call: PluginCall) {
        if (gyroSensor == null) { call.reject("Gyroscope not available on this device"); return }
        val cfgObj = call.getObject("config")
        processor.config = if (cfgObj != null) {
            // Preview ignores activation mode and the enabled flag: it is a test screen.
            parseGyroConfigObject(org.json.JSONObject(cfgObj.toString())).copy(enabled = true)
        } else GyroConfig(enabled = true)
        unregister()
        processor.reset(SystemClock.elapsedRealtimeNanos())
        lastPreviewEmitNanos = 0L
        mode = Mode.PREVIEW
        if (!register()) { mode = Mode.IDLE; call.reject("Could not register gyroscope listener"); return }
        call.resolve()
    }

    @PluginMethod
    fun stopPreview(call: PluginCall) {
        stopAll()
        call.resolve()
    }

    /** Update the preview config live while the user drags sliders. */
    @PluginMethod
    fun updatePreviewConfig(call: PluginCall) {
        val cfgObj = call.getObject("config")
        if (cfgObj != null && mode == Mode.PREVIEW) {
            processor.config = parseGyroConfigObject(org.json.JSONObject(cfgObj.toString())).copy(enabled = true)
        }
        call.resolve()
    }

    /** The device must be lying still. Result is delivered via calibrationComplete / calibrationFailed. */
    @PluginMethod
    fun calibrate(call: PluginCall) {
        if (gyroSensor == null) { call.reject("Gyroscope not available"); return }
        unregister()
        synchronized(calibrationSamples) { calibrationSamples.clear() }
        biasX = 0f; biasY = 0f; biasZ = 0f
        mode = Mode.CALIBRATING
        if (!register()) { mode = Mode.IDLE; call.reject("Could not register gyroscope listener"); return }
        mainHandler.removeCallbacks(calibrationTimeout)
        mainHandler.postDelayed(calibrationTimeout, calibrationTimeoutMs)
        val ret = JSObject()
        ret.put("message", "Calibration started: keep the phone still")
        call.resolve(ret)
    }

    private fun finishCalibration(timedOut: Boolean) {
        mainHandler.removeCallbacks(calibrationTimeout)
        val samples: List<FloatArray>
        synchronized(calibrationSamples) {
            samples = calibrationSamples.toList()
            calibrationSamples.clear()
        }
        unregister()
        val bias = if (timedOut) null else GyroProcessor.computeBias(samples)
        val ret = JSObject()
        if (bias != null) {
            biasX = bias[0]; biasY = bias[1]; biasZ = bias[2]
            ret.put("biasX", bias[0].toDouble())
            ret.put("biasY", bias[1].toDouble())
            ret.put("biasZ", bias[2].toDouble())
            notifyListeners("calibrationComplete", ret)
        } else {
            ret.put("reason", if (timedOut) "timeout" else "device_moved")
            notifyListeners("calibrationFailed", ret)
        }
    }

    private fun stopAll() {
        mainHandler.removeCallbacks(calibrationTimeout)
        unregister()
        synchronized(calibrationSamples) { calibrationSamples.clear() }
    }

    // Lifecycle: never keep the sensor running while the UI is paused or destroyed.
    override fun handleOnPause() { super.handleOnPause(); stopAll() }
    override fun handleOnDestroy() { super.handleOnDestroy(); stopAll() }

    private fun displayRotation(): Int = try {
        activity?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_90
    } catch (_: Exception) { Surface.ROTATION_90 }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.sensor.type != Sensor.TYPE_GYROSCOPE || event.values.size < 3) return
        val gx = event.values[0]; val gy = event.values[1]; val gz = event.values[2]
        when (mode) {
            Mode.CALIBRATING -> {
                var done = false
                synchronized(calibrationSamples) {
                    if (calibrationSamples.size < maxCalibrationSamples) calibrationSamples.add(floatArrayOf(gx, gy, gz))
                    done = calibrationSamples.size >= calibrationTargetSamples
                }
                if (done) mainHandler.post { if (mode == Mode.CALIBRATING) finishCalibration(timedOut = false) }
            }
            Mode.RAW -> {
                val ret = JSObject()
                ret.put("x", (gx - biasX).toDouble())
                ret.put("y", (gy - biasY).toDouble())
                ret.put("z", (gz - biasZ).toDouble())
                ret.put("timestamp", event.timestamp)
                notifyListeners("gyroEvent", ret)
            }
            Mode.PREVIEW -> {
                val rot = displayRotation()
                processor.process(gx, gy, gz, rot, event.timestamp)
                if (event.timestamp - lastPreviewEmitNanos >= previewIntervalNanos) {
                    lastPreviewEmitNanos = event.timestamp
                    val (yaw, pitch) = GyroProcessor.mapToScreen(
                        gx - processor.config.biasX, gy - processor.config.biasY, gz - processor.config.biasZ, rot
                    )
                    val ret = JSObject()
                    ret.put("x", processor.outX.toDouble())      // processed stick output, -1..1
                    ret.put("y", processor.outY.toDouble())
                    ret.put("rawYaw", yaw.toDouble())            // rad/s after bias + orientation
                    ret.put("rawPitch", pitch.toDouble())
                    notifyListeners("gyroPreview", ret)
                }
            }
            Mode.IDLE -> {}
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
