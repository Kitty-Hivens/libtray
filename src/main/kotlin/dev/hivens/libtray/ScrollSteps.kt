package dev.hivens.libtray

import kotlin.math.abs

/**
 * Turns a stream of wheel or touchpad deltas on one axis into whole steps of
 * [unit]. What does not make a full step is kept for the next delta, and
 * dropped when the direction turns, so a reversal answers at once.
 */
internal class ScrollSteps(private val unit: Double) {
    private var rest = 0.0

    /** Steps completed by [delta], with its sign. */
    fun add(delta: Double): Int {
        if (delta * rest < 0) rest = 0.0
        rest += delta
        val steps = (rest / unit).toInt()
        rest -= steps * unit
        return steps
    }

    fun reset() {
        rest = 0.0
    }
}

/** The event for [steps] on one axis, positive up or left and never 0. */
internal fun scrolled(steps: Int, horizontal: Boolean): TrayEvent.Scrolled {
    val direction = when {
        horizontal -> if (steps > 0) TrayEvent.ScrollDirection.LEFT else TrayEvent.ScrollDirection.RIGHT
        else       -> if (steps > 0) TrayEvent.ScrollDirection.UP else TrayEvent.ScrollDirection.DOWN
    }
    return TrayEvent.Scrolled(direction, abs(steps))
}
