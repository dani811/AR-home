package io.arhome.finder

import kotlin.math.abs

/**
 * Compares the heading ARCore gives with the one of the gyroscope. The gyroscope drifts slowly but never jumps, so a
 * sudden difference means that ARCore has changed its coordinates. Both know which way is down, so heading is enough.
 */
class HeadingGuard {
    private var reference: Double? = null
    private var lastNs = 0L
    private var odd = 0

    /** What to add to the gyroscope heading to get the ARCore one, or null before the first good frame. */
    val offset: Double? get() = reference

    /**
     * One tracked frame. Returns the correction, in radians, that brings ARCore headings back to those from before a
     * jump, or null when there was none.
     */
    fun add(timestampNs: Long, arYaw: Double, gyroYaw: Double): Double? {
        val now = LiveLinker.wrap(arYaw - gyroYaw)
        val before = reference
        if (before == null) { reference = now; lastNs = timestampNs; return null }
        val gap = LiveLinker.wrap(now - before)
        if (abs(gap) < JUMP) {
            odd = 0
            // Follows the slow drift of the gyroscope.
            val seconds = ((timestampNs - lastNs) / 1e9).coerceIn(0.0, 1.0)
            reference = LiveLinker.wrap(before + gap * (seconds / FOLLOW_SECONDS))
            lastNs = timestampNs
            return null
        }
        // A single frame can disagree because the two clocks are not exactly the same.
        if (++odd < CONFIRM) return null
        odd = 0; reference = now; lastNs = timestampNs
        return -gap
    }

    companion object {
        val JUMP = Math.toRadians(10.0)
        private const val CONFIRM = 6
        private const val FOLLOW_SECONDS = 4.0
    }
}
