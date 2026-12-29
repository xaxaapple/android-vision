package dev.kurucan.vision

/**
 * Touching a nearby panel with the index fingertip. [distance]: fingertip height above the panel (meters,
 * positive in front of it). The thresholds are generous because depth from one camera is only approximate.
 */
class DirectTouch {
    enum class Event { NONE, DOWN, UP }

    var down = false
        private set
    private var wasInFront = false

    fun update(distance: Float, inside: Boolean): Event {
        if (down) {
            if (distance > RELEASE || distance < -THROUGH) {
                down = false
                wasInFront = distance > RELEASE
                return Event.UP
            }
            return Event.NONE
        }
        if (distance > PRESS) {
            wasInFront = true
            return Event.NONE
        }
        // Only a finger coming from the front presses; one that appears behind the panel does not.
        val pressed = wasInFront && inside && distance > -THROUGH
        wasInFront = false
        if (!pressed) return Event.NONE
        down = true
        return Event.DOWN
    }

    fun reset(): Event {
        wasInFront = false
        if (!down) return Event.NONE
        down = false
        return Event.UP
    }

    private companion object {
        const val PRESS = 0.01f
        const val RELEASE = 0.035f
        const val THROUGH = 0.15f
    }
}
