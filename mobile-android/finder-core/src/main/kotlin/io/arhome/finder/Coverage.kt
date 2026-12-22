package io.arhome.finder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * What has been photographed around the user, as a grid: one row straight ahead and one down, [COLUMNS] boxes each.
 * A box is done when it was seen from two places and its views are tied to the box above or below, because those
 * ties are what holds the room together when a plain wall breaks the row. The ceiling is not requested: it is
 * plain, nothing is stored there, and looking at it makes ARCore lose its place.
 */
class Coverage {
    enum class Lap(val pitch: Double) { FRONT(0.0), DOWN(-40.0), UP(45.0) }
    enum class Box { EMPTY, /** Only seen while turning on the spot. */ FLAT, /** Good, but not tied up and down. */ LOOSE, DONE }
    class Cell(val lap: Lap, val column: Int)

    class State(val boxes: Map<Lap, List<Box>>, /** Columns where the two rows are tied. */ val tied: BooleanArray) {
        /** The first row can only be tied once there is something below it. */
        fun complete(cell: Cell) = boxes.getValue(cell.lap)[cell.column].let { it == Box.DONE || (it == Box.LOOSE && cell.lap == Lap.FRONT) }
        fun fraction(lap: Lap) = (0 until COLUMNS).count { complete(Cell(lap, it)) }.toDouble() / COLUMNS
        /** First row that still needs photos, or null when all are done. */
        val next: Lap? get() = REQUIRED.firstOrNull { fraction(it) < DONE }

        /** Closest box to do in the current row, starting with the one the user is looking at. */
        fun target(yaw: Double): Cell? = next?.let { lap ->
            (0 until COLUMNS).map { Cell(lap, it) }.filterNot(::complete).minByOrNull { abs(turn(yaw, center(it.column))) }
        }
    }

    private class Shot(val pose: RigidPose, val yaw: Double, val lap: Lap)
    private val shots = HashMap<String, Shot>()
    private val ties = BooleanArray(COLUMNS)

    fun add(id: String, pose: RigidPose) { val (yaw, pitch) = direction(pose); shots[id] = Shot(pose, yaw, lapOf(pitch)) }

    /** Two photos proved to show the same place. Only ties between rows are counted. */
    fun tie(a: String, b: String) {
        val p = shots[a] ?: return; val q = shots[b] ?: return
        if (p.lap == q.lap) return
        for (shot in listOf(p, q)) ties[column(shot.yaw)] = true
    }

    fun state(): State {
        // A photo is about two boxes wide, so a tie also holds the boxes on its sides.
        val held = BooleanArray(COLUMNS) { c -> (-1..1).any { ties[(c + it + COLUMNS) % COLUMNS] } }
        return State(REQUIRED.associateWith { lap -> List(COLUMNS) { c -> grade(lap, center(c)).let { if (it == Box.LOOSE && held[c]) Box.DONE else it } } }, held)
    }

    private fun grade(lap: Lap, yaw: Double): Box {
        val reach = Math.toRadians(if (lap == Lap.FRONT) 22.0 else 28.0)
        val seen = shots.values.filter { it.lap == lap && abs(turn(it.yaw, yaw)) < reach }
        return when {
            seen.isEmpty() -> Box.EMPTY
            seen.any { a -> seen.any { b -> distance(a.pose.t, b.pose.t) >= PARALLAX_METERS } } -> Box.LOOSE
            else -> Box.FLAT
        }
    }

    companion object {
        val REQUIRED = listOf(Lap.FRONT, Lap.DOWN)
        const val COLUMNS = 12
        /** One box may stay undone: some are only a plain wall. */
        const val DONE = 0.9
        private const val PARALLAX_METERS = 0.18

        fun lapOf(pitchDegrees: Double) = when { pitchDegrees > 22 -> Lap.UP; pitchDegrees < -22 -> Lap.DOWN; else -> Lap.FRONT }
        fun center(column: Int) = turn(0.0, column * 2 * PI / COLUMNS)
        fun column(yaw: Double) = Math.floorMod((yaw * COLUMNS / (2 * PI)).roundToInt(), COLUMNS)

        /** Yaw in radians, growing to the right, and pitch in degrees of the camera axis. ARCore +Y is up. */
        fun direction(pose: RigidPose): Pair<Double, Double> {
            val f = pose.rotate(doubleArrayOf(0.0, 0.0, -1.0))
            return atan2(f[0], -f[2]) to Math.toDegrees(asin(f[1].coerceIn(-1.0, 1.0)))
        }

        /** Shortest turn between two headings, positive to the right. */
        fun turn(from: Double, to: Double): Double = LiveLinker.wrap(to - from)
    }
}
