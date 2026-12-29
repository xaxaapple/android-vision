package dev.kurucan.vision

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sensor protocol of the Gear VR headset (same as the Oculus DK1, as documented by OpenHMD) and the
 * orientation filter for it. No Android classes, so it is unit tested. Headset axes: x right, y up, z back.
 */
object GearVrProtocol {
    /** Feature report 8: keeps the sensor streaming for [intervalMs]. */
    fun keepAlive(intervalMs: Int) = byteArrayOf(8, 0, 0, (intervalMs and 255).toByte(), (intervalMs shr 8).toByte())

    class Sample(val accel: FloatArray, val gyro: FloatArray)

    /** Three signed 21-bit values packed into 8 bytes; units of 1/10000 (m/s² or rad/s). */
    fun vector(b: ByteArray, at: Int): FloatArray {
        fun u(i: Int) = b[at + i].toInt() and 255
        val x = (u(0) shl 24) or (u(1) shl 16) or ((u(2) and 0xF8) shl 8)
        val y = ((u(2) and 0x07) shl 29) or (u(3) shl 21) or (u(4) shl 13) or ((u(5) and 0xC0) shl 5)
        val z = ((u(5) and 0x3F) shl 26) or (u(6) shl 18) or (u(7) shl 10)
        return floatArrayOf((x shr 11) * 1e-4f, (y shr 11) * 1e-4f, (z shr 11) * 1e-4f)
    }

    /** null if this is not a sensor report. */
    fun parse(b: ByteArray, size: Int): List<Sample>? {
        if (size != 62 && size != 64) return null
        val count = (b[1].toInt() and 255).coerceAtMost(3)
        return List(count) { Sample(vector(b, 8 + it * 16), vector(b, 16 + it * 16)) }
    }
}

/** Gyroscope integration, leaning toward gravity so that pitch and roll don't drift. */
class GyroFusion {
    /** Head-to-world quaternion x, y, z, w. */
    val q = floatArrayOf(0f, 0f, 0f, 1f)
    private val next = FloatArray(4)
    private var first = true

    fun update(accel: FloatArray, gyro: FloatArray, dt: Float) {
        var wx = gyro[0]; var wy = gyro[1]; var wz = gyro[2]
        val n = sqrt(accel[0] * accel[0] + accel[1] * accel[1] + accel[2] * accel[2])
        if (n in 8.8f..10.8f) {
            val (x, y, z, w) = q
            // World "up" as the head sees it.
            val ux = 2 * (x * y + z * w); val uy = 1 - 2 * (x * x + z * z); val uz = 2 * (y * z - x * w)
            val ax = accel[0] / n; val ay = accel[1] / n; val az = accel[2] / n
            val k = if (first) 1f / dt.coerceAtLeast(1e-4f) else 0.5f
            first = false
            wx += (ay * uz - az * uy) * k
            wy += (az * ux - ax * uz) * k
            wz += (ax * uy - ay * ux) * k
        }
        val w = sqrt(wx * wx + wy * wy + wz * wz)
        if (w < 1e-6f) return
        val s = sin(w * dt / 2f) / w
        val c = cos(w * dt / 2f)
        val x = wx * s; val y = wy * s; val z = wz * s
        next[0] = q[3] * x + q[0] * c + q[1] * z - q[2] * y
        next[1] = q[3] * y - q[0] * z + q[1] * c + q[2] * x
        next[2] = q[3] * z + q[0] * y - q[1] * x + q[2] * c
        next[3] = q[3] * c - q[0] * x - q[1] * y - q[2] * z
        val m = sqrt(next[0] * next[0] + next[1] * next[1] + next[2] * next[2] + next[3] * next[3])
        for (i in 0..3) q[i] = next[i] / m
    }
}

/** Lens of the Gear VR SM-R325: factory radial curve (values as published in tiann/iDroid's Gear VR support). */
object GearVrLens {
    private val k = floatArrayOf(1f, 1.028f, 1.0614f, 1.1022f, 1.1532f, 1.2154f, 1.2939f, 1.4002f, 1.5476f, 1.7573f, 2.025f)
    const val SCREEN_TO_LENS = 0.0398f
    private const val TAN_MAX = 1.0176f

    fun distort(r: Float): Float {
        val t = (r / TAN_MAX).coerceAtLeast(0f) * 10f
        val i = t.toInt()
        if (i >= 10) return r * k[10]
        val f = t - i
        val p0 = k[maxOf(i - 1, 0)]; val p1 = k[i]; val p2 = k[minOf(i + 1, 10)]; val p3 = k[minOf(i + 2, 10)]
        return r * 0.5f * (2 * p1 + (p2 - p0) * f + (2 * p0 - 5 * p1 + 4 * p2 - p3) * f * f + (3 * p1 - p0 - 3 * p2 + p3) * f * f * f)
    }
}
