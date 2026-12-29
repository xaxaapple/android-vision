package dev.kurucan.vision

/**
 * A typing tap of one index finger on a surface: the fingertip dips quickly relative to its knuckle, then stops.
 * [drop] is (tip.y - knuckle.y) / palm size, so hand movement and distance don't matter.
 */
class TapDetector {
    private var last = 0f
    private var time = 0L
    private var falling = 0f
    private var blockedUntil = 0L

    fun update(drop: Float, now: Long): Boolean {
        val dt = now - time
        val delta = drop - last
        last = drop
        time = now
        if (dt <= 0 || dt > 200) {
            falling = 0f
            return false
        }
        if (delta < -0.02f) {
            falling -= delta
            return false
        }
        val tap = falling > 0.16f && now >= blockedUntil
        falling = 0f
        if (tap) blockedUntil = now + 160
        return tap
    }
}
