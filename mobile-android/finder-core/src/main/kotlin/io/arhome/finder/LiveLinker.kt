package io.arhome.finder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point

/**
 * Checks each new photo against the ones already taken, while the user can still go back and fix it.
 * Not thread safe: the owner calls it from one worker.
 */
class LiveLinker(private val engine: XFeatEngine) {
    enum class Link {
        /** Fits the previous photos and their coordinates. */ SAME,
        /** Shows a known place but ARCore changed its coordinates: a new piece, joined by what it sees. */ BRIDGE,
        /** Shows nothing known. */ ALONE,
    }

    class Known(val photo: RoomMapBuilder.Photo, val piece: Int, val strength: Int)
    /** Overlap with a known photo. [dx],[dy]: how far, in pixels, the known view is from the centre of this one. */
    class Overlap(val known: Known, val inliers: Int, val dx: Double, val dy: Double, val yawOffset: Double)

    private val known = ArrayList<Known>()
    val size get() = known.size
    var piece = 0
        private set
    /** Photos tying the current piece to an earlier one. The first piece needs none. */
    var bridges = BRIDGES_NEEDED
        private set
    /** Rotation about the vertical that brings the current piece's directions to those of the first one, radians. */
    var yawOffset = 0.0
        private set
    private val offsets = HashMap<Int, Double>().apply { put(0, 0.0) }

    val joined get() = bridges >= BRIDGES_NEEDED

    /** Latest photo with enough detail to be recognized again. */
    fun landmark(): Known? = known.lastOrNull { it.strength >= LANDMARK_MATCHES } ?: known.maxByOrNull { it.strength }

    fun add(photo: RoomMapBuilder.Photo): Link {
        if (known.isEmpty() || loose) { loose = false; known += Known(photo, piece, 0); return Link.SAME }
        // Usual case first: continuing from the last photos costs one or two comparisons.
        if (joined) for (k in known.takeLast(2).reversed()) if (k.piece == piece) {
            val pairs = engine.match(photo.features, k.photo.features)
            if (RoomMapBuilder.consistent(photo, k.photo, pairs)) { known += Known(photo, piece, pairs.size / 2); return Link.SAME }
        }
        val recent = known.takeLast(3)
        val candidates = (recent + shortlist(photo.features)).distinct()
        var strongest = 0
        var same = false
        for (k in candidates) {
            val pairs = engine.match(photo.features, k.photo.features)
            strongest = maxOf(strongest, pairs.size / 2)
            if (k.piece == piece && RoomMapBuilder.consistent(photo, k.photo, pairs)) same = true
        }
        val overlap = if (same && joined) null else find(photo, candidates.filter { !same || it.piece != piece })
        if (same) {
            if (!joined && overlap != null) bridges++
            known += Known(photo, piece, strongest)
            return Link.SAME
        }
        if (overlap == null) return Link.ALONE
        startPiece()
        bridges = 1
        yawOffset = overlap.yawOffset
        offsets[piece] = yawOffset
        known += Known(photo, piece, strongest)
        return Link.BRIDGE
    }

    /**
     * Older photos, not the ones just before, that show the same place as this one just added: the row above or below
     * and the beginning of the lap. They hold the room together where the row breaks. [skip]: rows already tied here.
     */
    fun ties(photo: RoomMapBuilder.Photo, skipRows: Boolean): List<String> {
        val at = known.indexOfFirst { it.photo === photo }
        if (at < 1) return emptyList()
        fun straight(k: Known) = turn(offsets[k.piece] ?: 0.0).compose(k.photo.mapFromCamera)
        val here = straight(known[at]); val lap = Coverage.lapOf(Coverage.direction(here).second)
        val out = ArrayList<String>()
        // Consecutive photos were already compared when added.
        known.getOrNull(at - 1)?.takeIf { it.piece == known[at].piece && known[at].strength >= RoomMapBuilder.MIN_MATCHES }?.let { out += it.photo.id }
        val views = known.take(at - 1).map { it to straight(it) }.map { (k, p) -> Triple(k, p, p.angleDegreesTo(here)) }.filter { it.third < TIE_DEGREES }
        val row = if (skipRows) null else views.filter { Coverage.lapOf(Coverage.direction(it.second).second) != lap }.minByOrNull { it.third }
        val start = views.filter { at - known.indexOf(it.first) > LAP_PHOTOS && it !== row }.minByOrNull { it.third }
        for ((k, _, _) in listOfNotNull(row, start)) {
            val pairs = engine.match(photo.features, k.photo.features)
            if (sameScene(photo, k.photo, pairs).size >= MIN_OVERLAP) out += k.photo.id
        }
        return out
    }

    /** The user goes on without joining: the next photo starts a piece whatever it shows. */
    fun startLoose() { startPiece(); bridges = BRIDGES_NEEDED; offsets[piece] = yawOffset; loose = true }
    private var loose = false

    private fun startPiece() { piece = (known.maxOfOrNull { it.piece } ?: piece).coerceAtLeast(piece) + 1 }

    /** Does this view show a place already photographed? */
    fun find(photo: RoomMapBuilder.Photo): Overlap? = find(photo, (listOfNotNull(landmark()) + shortlist(photo.features)).distinct())

    private fun shortlist(f: Features) = known.map { it to engine.match(f, it.photo.features, 400).size }
        .sortedByDescending { it.second }.take(3).map { it.first }

    private fun find(photo: RoomMapBuilder.Photo, candidates: List<Known>): Overlap? = candidates.mapNotNull { k ->
        val pairs = engine.match(photo.features, k.photo.features)
        val good = sameScene(photo, k.photo, pairs)
        if (good.size < MIN_OVERLAP || good.size * 2 < pairs.size / 2) return@mapNotNull null
        val dx = good.map { photo.features.x(pairs[it * 2]) - k.photo.features.x(pairs[it * 2 + 1]) }.sorted()[good.size / 2]
        val dy = good.map { photo.features.y(pairs[it * 2]) - k.photo.features.y(pairs[it * 2 + 1]) }.sorted()[good.size / 2]
        Overlap(k, good.size, dx, dy, wrap((offsets[k.piece] ?: 0.0) + yaw(photo, k.photo, good, pairs)))
    }.maxByOrNull { it.inliers }

    /** ARCore always knows which way is down, so two coordinate systems only differ in heading. */
    private fun yaw(a: RoomMapBuilder.Photo, b: RoomMapBuilder.Photo, good: List<Int>, pairs: IntArray): Double {
        fun heading(p: RoomMapBuilder.Photo, i: Int) = p.mapFromCamera.rotate(ray(p.k, p.features.x(i), p.features.y(i))).let { atan2(it[0], -it[2]) }
        val turns = good.map { wrap(heading(b, pairs[it * 2 + 1]) - heading(a, pairs[it * 2])) }
        val first = turns[turns.size / 2]
        return wrap(first + turns.map { wrap(it - first) }.sorted()[turns.size / 2])
    }

    companion object {
        const val BRIDGES_NEEDED = 3
        const val MIN_OVERLAP = 35
        private const val LANDMARK_MATCHES = 200
        private const val TIE_DEGREES = 48.0
        private const val LAP_PHOTOS = 12

        /** Matches that fit one same rigid scene seen from two places, whatever the poses say. */
        internal fun sameScene(a: RoomMapBuilder.Photo, b: RoomMapBuilder.Photo, pairs: IntArray): List<Int> {
            val n = pairs.size / 2
            if (n < MIN_OVERLAP) return emptyList()
            // Normalized coordinates, because both images have their own calibration.
            fun points(p: RoomMapBuilder.Photo, side: Int) = MatOfPoint2f().apply {
                fromList(List(n) { Point((p.features.x(pairs[it * 2 + side]) - p.k.cx) / p.k.fx, (p.features.y(pairs[it * 2 + side]) - p.k.cy) / p.k.fy) })
            }
            val pa = points(a, 0); val pb = points(b, 1); val mask = Mat(); val eye = Mat.eye(3, 3, CvType.CV_64F)
            try {
                val e = Calib3d.findEssentialMat(pa, pb, eye, Calib3d.RANSAC, 0.999, 2.0 / a.k.fx, 500, mask)
                e.release()
                if (mask.empty() || Core.countNonZero(mask) < MIN_OVERLAP) return emptyList()
                return (0 until n).filter { mask.get(it, 0)[0] != 0.0 }
            } finally { listOf(pa, pb, mask, eye).forEach { it.release() } }
        }

        fun wrap(a: Double): Double { var x = a; while (x > PI) x -= 2 * PI; while (x < -PI) x += 2 * PI; return x }

        /** 1 when the view is on top of the known one, 0 when it is a third of the image away or more. */
        fun fit(o: Overlap): Double = (1 - hypot(o.dx, o.dy) / 210).coerceIn(0.0, 1.0)

        fun turn(yaw: Double) = RigidPose(RigidPose.rotation(doubleArrayOf(0.0, -yaw, 0.0)), DoubleArray(3))
    }
}

/** Where a past photo falls on the current screen: x,y of its four corners in image order, or null if partly behind. */
object GhostFrame {
    fun corners(view: FloatArray, projection: FloatArray, camera: RigidPose, k: Intrinsics, meters: Double, width: Int, height: Int): FloatArray? {
        val out = FloatArray(8)
        listOf(0.0 to 0.0, 640.0 to 0.0, 640.0 to 480.0, 0.0 to 480.0).forEachIndexed { n, (x, y) ->
            val r = ray(k, x, y)
            val p = Pointer.of(view, projection, camera.apply(DoubleArray(3) { r[it] * meters }), width, height)
            if (!p.inFront || abs(p.x) > width * 6 || abs(p.y) > height * 6) return null
            out[n * 2] = p.x; out[n * 2 + 1] = p.y
        }
        return out
    }
}
