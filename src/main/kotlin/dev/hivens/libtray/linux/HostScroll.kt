package dev.hivens.libtray.linux

import dev.hivens.libtray.ScrollSteps

/**
 * Reads the `delta` of the SNI `Scroll` call, whose unit and sign the spec
 * leaves open. Two conventions are in use, with opposite signs:
 *
 *  - Qt hosts (Plasma, Quickshell shells) pass `angleDelta`: 120 for a wheel
 *    notch, less for a touchpad, positive up and left.
 *  - waybar, swaybar and the GNOME extension pass GTK steps: 1 for a notch,
 *    a few for a fast flick, positive down and right.
 *
 * Nothing in the call names the convention, so the size decides. One delta of
 * [QT_MIN_DELTA] or more marks the host as Qt, and its small touchpad deltas
 * are then read as such too. Until then a slow first touchpad move from a Qt
 * host is taken for GTK steps.
 */
internal class HostScroll {
    private var qt = false
    private val vertical = ScrollSteps(QT_NOTCH)
    private val horizontal = ScrollSteps(QT_NOTCH)

    /** Whole steps [delta] completes, positive up or left. */
    fun steps(delta: Int, isHorizontal: Boolean): Int {
        if (delta >= QT_MIN_DELTA || delta <= -QT_MIN_DELTA) qt = true
        if (!qt) return -delta
        return (if (isHorizontal) horizontal else vertical).add(delta.toDouble())
    }

    /** Forget the host's convention, as another host may have taken over. */
    fun reset() {
        qt = false
        vertical.reset()
        horizontal.reset()
    }

    private companion object {
        const val QT_NOTCH = 120.0

        /** An eighth of a notch, what a high resolution wheel sends at its finest. */
        const val QT_MIN_DELTA = 15
    }
}
