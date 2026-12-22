package io.arhome.finder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2

/** What has been photographed around the user, in two laps: straight ahead and down. The ceiling is not
 * requested: it is plain, nothing is stored there, and looking at it makes ARCore lose its place. */
class Coverage {
    enum class Lap(val pitch: Double) { FRONT(0.0), DOWN(-45.0), UP(45.0) }

    /** 0 = not seen, 1 = only seen while turning on the spot, 2 = good. */
    class State(val laps: Map<Lap, IntArray>) {
        fun fraction(lap: Lap) = laps.getValue(lap).count { it == 2 }.toDouble() / SECTORS
        /** First lap that still needs photos, or null when all are done. */
        val next: Lap? get() = REQUIRED.firstOrNull { fraction(it) < DONE }
    }

    private class Shot(val pose: RigidPose, val yaw: Double, val lap: Lap)
    private val shots = ArrayList<Shot>()

    fun add(pose: RigidPose) { val (yaw, pitch) = direction(pose); shots += Shot(pose, yaw, lapOf(pitch)) }

    fun state() = State(Lap.entries.associateWith { lap ->
        IntArray(SECTORS) { sector -> grade(lap, (sector + .5) * 2 * PI / SECTORS - PI) }
    })

    /** Same grading for the zone the camera is looking at now. */
    fun grade(pose: RigidPose): Int { val (yaw, pitch) = direction(pose); return grade(lapOf(pitch), yaw) }

    private fun grade(lap: Lap, yaw: Double): Int {
        val reach = Math.toRadians(if (lap == Lap.FRONT) 20.0 else 28.0)
        val seen = shots.filter { it.lap == lap && turn(it.yaw, yaw) < reach }
        return when {
            seen.isEmpty() -> 0
            seen.any { a -> seen.any { b -> distance(a.pose.t, b.pose.t) >= PARALLAX_METERS } } -> 2
            else -> 1
        }
    }

    companion object {
        val REQUIRED = listOf(Lap.FRONT, Lap.DOWN)
        const val SECTORS = 24
        const val DONE = 0.85
        private const val PARALLAX_METERS = 0.18

        fun lapOf(pitchDegrees: Double) = when { pitchDegrees > 22 -> Lap.UP; pitchDegrees < -22 -> Lap.DOWN; else -> Lap.FRONT }

        /** Yaw in radians and pitch in degrees of the camera axis. ARCore +Y is up. */
        fun direction(pose: RigidPose): Pair<Double, Double> {
            val f = pose.rotate(doubleArrayOf(0.0, 0.0, -1.0))
            return atan2(f[0], -f[2]) to Math.toDegrees(asin(f[1].coerceIn(-1.0, 1.0)))
        }

        private fun turn(a: Double, b: Double): Double { val d = abs(a - b) % (2 * PI); return if (d > PI) 2 * PI - d else d }
    }
}
