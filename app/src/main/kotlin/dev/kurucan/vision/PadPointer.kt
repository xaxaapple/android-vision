package dev.kurucan.vision

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.InputDevice

/** A DualSense as a laser pointer, from the gamepad's own gyroscope (Android 12+). */
class PadPointer : SensorEventListener {
    private var sensors: SensorManager? = null
    private val fusion = GyroFusion()
    private val accel = FloatArray(3)
    private var last = 0L
    private val lock = Any()
    private var yawZero = 0f
    @Volatile var active = false
        private set

    private fun heading(q: FloatArray) = kotlin.math.atan2(2f * (q[0] * q[2] + q[3] * q[1]), 1f - 2f * (q[0] * q[0] + q[1] * q[1]))

    /** Turns the pointer on, with "forward" taken as the gaze direction [gazeYaw] (radians), or off. */
    fun toggle(device: InputDevice, gazeYaw: Float): Boolean {
        if (active) {
            stop()
            return false
        }
        val manager = device.sensorManager
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return false
        manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
        manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sensors = manager
        synchronized(lock) { yawZero = heading(fusion.q) - gazeYaw }
        active = true
        return true
    }

    fun stop() {
        sensors?.unregisterListener(this)
        sensors = null
        last = 0L
        active = false
    }

    /** World direction the gamepad points at. */
    fun direction(out: FloatArray) = synchronized(lock) {
        val (x, y, z, w) = fusion.q
        val fx = -2f * (x * z + w * y)
        val fy = -2f * (y * z - w * x)
        val fz = -(1f - 2f * (x * x + y * y))
        val c = kotlin.math.cos(-yawZero)
        val s = kotlin.math.sin(-yawZero)
        out[0] = fx * c + fz * s
        out[1] = fy
        out[2] = -fx * s + fz * c
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            e.values.copyInto(accel, 0, 0, 3)
            return
        }
        val dt = if (last == 0L) 0f else ((e.timestamp - last) * 1e-9f).coerceAtMost(0.05f)
        last = e.timestamp
        if (dt > 0f) synchronized(lock) { fusion.update(accel, e.values, dt) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
