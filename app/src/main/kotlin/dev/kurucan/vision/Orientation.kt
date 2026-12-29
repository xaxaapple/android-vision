package dev.kurucan.vision

/** Where head orientation comes from: the phone's sensors or a headset's. Rotations are head-to-world. */
interface Orientation {
    val ready: Boolean
    val turnRate: Float
    fun recenter()
    fun correctYaw(delta: Float)
    fun read(out: FloatArray, displayRotation: Int)
    fun readAt(time: Long, out: FloatArray, displayRotation: Int)
}
