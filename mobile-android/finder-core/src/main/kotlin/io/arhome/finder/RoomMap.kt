package io.arhome.finder

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot

/** One photo: camera pose in the map frame, its features and the 3D point (NaN when unknown) of each one. */
class MapFrame(val id: String, val mapFromCamera: RigidPose, val k: Intrinsics, val features: Features, val points: FloatArray) {
    val pointCount: Int get() = (0 until features.count).count { has(it) }
    fun has(i: Int) = !points[i * 3].isNaN()
    fun point(i: Int) = DoubleArray(3) { points[i * 3 + it].toDouble() }
}

class RoomMap(val frames: List<MapFrame>) {
    /** Photos with enough 3D support to help a later localization. */
    val connectedFrames: Int get() = frames.count { it.pointCount >= MIN_CONNECTED_POINTS }

    /** Photos of zones where recognition has little to hold on to, worst first. */
    val weakFrames: List<String> get() = frames.filter { it.pointCount < WEAK_POINTS }.sortedBy { it.pointCount }.map { it.id }

    /** Distance to the mapped surface along a ray in map coordinates, or null when nothing was mapped there. */
    fun distanceAlong(origin: DoubleArray, direction: DoubleArray): Double? {
        val length = norm(direction)
        val near = ArrayList<Double>()
        for (f in frames) for (i in 0 until f.features.count) if (f.has(i)) {
            val p = f.point(i); val d = DoubleArray(3) { p[it] - origin[it] }
            val along = dot(d, direction) / length
            if (along > 0.15 && along / norm(d) > COS_RAY) near += along
        }
        if (near.size < 5) return null
        return near.sorted()[near.size / 2]
    }

    /**
     * Where a place of an [older] map of the same photos is in this one. The photos that see the place carry it, the
     * closest ones more, because each zone of the room may have moved differently.
     */
    fun carry(older: RoomMap, place: DoubleArray): DoubleArray {
        val now = frames.associateBy { it.id }
        val votes = older.frames.mapNotNull { f ->
            val c = f.mapFromCamera.inverse().apply(place)
            val e = project(f.k, c)
            val there = now[f.id] ?: return@mapNotNull null
            if (e == null || e[0] !in 0.0..640.0 || e[1] !in 0.0..480.0) null else there.mapFromCamera.apply(c) to 1 / dot(c, c)
        }
        if (votes.isEmpty()) return place
        val total = votes.sumOf { it.second }
        return DoubleArray(3) { a -> votes.sumOf { it.first[a] * it.second } / total }
    }

    fun save(file: File) {
        val pending = File(file.path + ".tmp")
        DataOutputStream(pending.outputStream().buffered()).use { out ->
            out.writeInt(MAGIC); out.writeInt(frames.size)
            for (f in frames) {
                out.writeUTF(f.id)
                (f.mapFromCamera.r + f.mapFromCamera.t).forEach(out::writeDouble)
                listOf(f.k.fx, f.k.fy, f.k.cx, f.k.cy).forEach(out::writeDouble)
                out.writeInt(f.features.count)
                for (a in listOf(f.features.points, f.features.descriptors, f.points)) {
                    val bytes = ByteBuffer.allocate(a.size * 4); bytes.asFloatBuffer().put(a); out.write(bytes.array())
                }
            }
        }
        check(pending.renameTo(file)) { "No se pudo guardar el mapa" }
    }

    companion object {
        private const val COS_RAY = 0.9976 // 4 degrees
        private const val MAGIC = 0x41524832
        const val MIN_CONNECTED_POINTS = 60
        const val WEAK_POINTS = 150

        fun load(file: File): RoomMap = DataInputStream(file.inputStream().buffered(1 shl 16)).use { input ->
            require(input.readInt() == MAGIC) { "Formato de mapa desconocido" }
            fun floats(n: Int): FloatArray {
                val bytes = ByteArray(n * 4); input.readFully(bytes)
                return FloatArray(n).also { FloatBuffer.wrap(it).put(ByteBuffer.wrap(bytes).asFloatBuffer()) }
            }
            RoomMap(List(input.readInt()) {
                val id = input.readUTF()
                val pose = RigidPose(DoubleArray(9) { input.readDouble() }, DoubleArray(3) { input.readDouble() })
                val k = Intrinsics(input.readDouble(), input.readDouble(), input.readDouble(), input.readDouble())
                val n = input.readInt()
                MapFrame(id, pose, k, Features(n, floats(n * 2), floats(n * Features.DIMENSION)), floats(n * 3))
            })
        }
    }
}

/**
 * Every photo keeps its own points, so no zone of the room can use up a shared budget.
 *
 * ARCore can lose track on a plain wall or ceiling and come back in different coordinates. Photos are therefore
 * first split where the images contradict the poses, and each piece is put in place by recognizing it in the rest.
 * A piece that cannot be recognized is left out: a gap is harmless, a misplaced piece sends the user elsewhere.
 */
class RoomMapBuilder(private val engine: XFeatEngine) {
    /** [piece] changes when the capture already knew that ARCore had changed its coordinates. */
    class Photo(val id: String, val mapFromCamera: RigidPose, val k: Intrinsics, val features: Features, val piece: Int = 0)

    /** Photos grouped as captured and what happened to each group. Moves are metres from the ARCore position. */
    class Piece(val ids: List<String>, val placed: Boolean, val movedMeters: Double, val turnedDegrees: Double)
    var pieces: List<Piece> = emptyList()
        private set

    /** How well distant views agreed before and after moving all photos together, in pixels. Null if it was not done. */
    class Adjustment(val applied: Boolean, val links: Int, val before: Double, val after: Double, val maxMoveMeters: Double)
    var adjustment: Adjustment? = null
        private set

    private val matches = HashMap<Long, IntArray>()

    fun build(photos: List<Photo>, adjust: Boolean = true, progress: (Int, Int) -> Unit = { _, _ -> }): RoomMap {
        matches.clear(); adjustment = null
        val placed = place(photos, progress).let { if (adjust) adjust(it) else it }
        val map = triangulateAll(placed) { done, all -> progress(photos.size + done * photos.size / all.coerceAtLeast(1), photos.size * 2) }
        matches.clear()
        return map
    }

    private fun match(photos: List<Photo>, i: Int, j: Int, key: (Photo) -> Int): IntArray =
        matches.getOrPut(key(photos[i]).toLong() shl 32 or key(photos[j]).toLong()) { engine.match(photos[i].features, photos[j].features) }

    private var order: Map<String, Int> = emptyMap()

    private fun place(photos: List<Photo>, progress: (Int, Int) -> Unit): List<Photo> {
        order = photos.withIndex().associate { it.value.id to it.index }
        val group = IntArray(photos.size) { it }
        fun root(i: Int): Int { var r = i; while (group[r] != r) r = group[r]; return r }
        for (i in photos.indices) {
            for (j in i + 1..minOf(i + LINK_WINDOW, photos.lastIndex)) {
                if (photos[i].piece == photos[j].piece && root(i) != root(j) && consistent(photos[i], photos[j], match(photos, i, j) { order.getValue(it.id) })) group[root(j)] = root(i)
            }
            progress(i / 2, photos.size * 2)
        }
        // Two stretches that see the same place and agree on where it is never lost their coordinates: the gap
        // between them was only a plain wall. Consecutive photos cannot tell; views from above, below or later can.
        val poses = photos.map { it.mapFromCamera }
        val votes = HashMap<Pair<Int, Int>, IntArray>()
        for (i in photos.indices) for (j in partners(poses, i)) if (root(i) != root(j) && photos[i].piece == photos[j].piece) {
            val pairs = match(photos, i, j) { order.getValue(it.id) }
            if (pairs.size / 2 < LiveLinker.MIN_OVERLAP) continue
            val good = LiveLinker.sameScene(photos[i], photos[j], pairs)
            if (good.size < LiveLinker.MIN_OVERLAP || good.size * 4 < pairs.size) continue
            val vote = votes.getOrPut(minOf(root(i), root(j)) to maxOf(root(i), root(j))) { IntArray(2) }
            if (consistent(photos[i], photos[j], pairs)) vote[0]++ else vote[1]++
        }
        for ((pair, vote) in votes) if (vote[0] >= MIN_VOTES && vote[0] >= vote[1] * 3) group[root(pair.second)] = root(pair.first)
        val groups = photos.indices.groupBy(::root).values.map { g -> g.map { photos[it] } }.sortedByDescending { it.size }
        if (groups.size == 1) { pieces = listOf(Piece(photos.map { it.id }, true, 0.0, 0.0)); return photos }

        val maps = groups.map { triangulateAll(it) { _, _ -> } }
        val base = maps.indices.maxByOrNull { n -> maps[n].frames.sumOf { it.pointCount } }!!
        val done = arrayListOf(maps[base])
        val result = ArrayList(groups[base])
        val waiting = (maps.indices - base).toMutableList()
        val report = arrayListOf(Piece(groups[base].map { it.id }, true, 0.0, 0.0))
        var advanced = true
        while (waiting.isNotEmpty() && advanced) {
            advanced = false
            val known = RoomMap(done.flatMap { it.frames })
            for (n in waiting.toList()) {
                val (move, kept) = locatePiece(groups[n], RoomLocator(engine, known)) ?: continue
                waiting.remove(n); advanced = true
                val center = groups[n][groups[n].size / 2].mapFromCamera
                report += Piece(kept.map { it.first.id }, true, distance(move.apply(center.t), center.t), move.angleDegreesTo(RigidPose.IDENTITY))
                val moved = kept.map { (it, own) -> Photo(it.id, own ?: move.compose(it.mapFromCamera), it.k, it.features, it.piece) }
                result += moved
                // Later pieces can hang from this one.
                done += triangulateAll(moved) { _, _ -> }
                progress(photos.size / 2 + (groups.size - waiting.size) * photos.size / groups.size / 2, photos.size * 2)
            }
        }
        waiting.forEach { n -> report += Piece(groups[n].map { it.id }, false, 0.0, 0.0) }
        pieces = report
        return result.sortedBy { order.getValue(it.id) }
    }

    private fun adjust(photos: List<Photo>): List<Photo> {
        val poses = photos.map { it.mapFromCamera }
        val links = photos.indices.flatMap { i -> partners(poses, i).mapNotNull { j ->
            val a = photos[i]; val b = photos[j]
            val pairs = match(photos, i, j) { order.getValue(it.id) }
            val good = LiveLinker.sameScene(a, b, pairs)
            if (good.size < LiveLinker.MIN_OVERLAP || good.size * 4 < pairs.size) return@mapNotNull null
            val some = if (good.size <= LINK_POINTS) good else List(LINK_POINTS) { good[it * good.size / LINK_POINTS] }
            val rays = DoubleArray(some.size * 4)
            some.forEachIndexed { n, m ->
                val u = ray(a.k, a.features.x(pairs[m * 2]), a.features.y(pairs[m * 2]))
                val v = ray(b.k, b.features.x(pairs[m * 2 + 1]), b.features.y(pairs[m * 2 + 1]))
                rays[n * 4] = u[0]; rays[n * 4 + 1] = u[1]; rays[n * 4 + 2] = v[0]; rays[n * 4 + 3] = v[1]
            }
            GlobalAdjustment.Link(i, j, rays)
        } }
        val piece = pieces.withIndex().flatMap { (n, p) -> p.ids.map { it to n } }.toMap()
        val step = BooleanArray(photos.size) { it > 0 && piece[photos[it].id] == piece[photos[it - 1].id] }
        val result = GlobalAdjustment.solve(poses, links, photos.first().k.fx, step)
        adjustment = Adjustment(result.applied, links.size, result.before, result.after, poses.indices.maxOf { distance(poses[it].t, result.poses[it].t) })
        return if (!result.applied) photos else photos.mapIndexed { i, p -> Photo(p.id, result.poses[i], p.k, p.features, p.piece) }
    }

    /** Movement of the whole piece and its photos, with their own pose where ARCore was wrong inside the piece too. */
    private fun locatePiece(piece: List<Photo>, locator: RoomLocator): Pair<RigidPose, List<Pair<Photo, RigidPose?>>>? {
        val step = maxOf(1.0, piece.size / PROBES.toDouble())
        val probes = generateSequence(0.0) { it + step }.map { it.toInt() }.takeWhile { it < piece.size }
            .plus(0 until minOf(LiveLinker.BRIDGES_NEEDED, piece.size)) // the user tied these to the rest
            .distinct().map { piece[it] }.toList()
        val readings = probes.mapNotNull { p -> locator.locate(p.features, p.k)?.let { p to SessionReading(p.mapFromCamera, it, 0L) } }
        if (readings.isEmpty()) return null
        val best = AlignmentTracker.agree(readings.map { it.second }, piece[piece.size / 2].mapFromCamera.t)
        val strength = best.sumOf { it.reading.inliers }
        val enough = when (best.size) { 1 -> piece.size == 1 && strength >= STRONG; 2 -> strength >= STRONG * 2; else -> true }
        if (!enough) return null
        val move = JointAlignment.refine(best.maxByOrNull { it.reading.inliers }!!.mapFromSession, best)
        val wrong = readings.filter { (p, r) ->
            r.reading.inliers >= 40 && (distance(move.apply(p.mapFromCamera.t), r.reading.mapFromCamera.t) > 0.35 ||
                move.compose(p.mapFromCamera).angleDegreesTo(r.reading.mapFromCamera) > 12)
        }.associate { it.first.id to it.second.reading }
        return move to piece.filter { p -> wrong[p.id].let { it == null || it.inliers >= STRONG } }.map { it to wrong[it.id]?.mapFromCamera }
    }

    private fun triangulateAll(photos: List<Photo>, progress: (Int, Int) -> Unit): RoomMap {
        val points = photos.map { FloatArray(it.features.count * 3) { Float.NaN } }
        val angles = photos.map { FloatArray(it.features.count) }
        val poses = photos.map { it.mapFromCamera }
        for (i in photos.indices) {
            for (j in partners(poses, i)) {
                val a = photos[i]; val b = photos[j]
                val pairs = match(photos, i, j) { order.getValue(it.id) }
                if (pairs.size / 2 < MIN_MATCHES) continue
                for (n in pairs.indices step 2) {
                    val p = pairs[n]; val q = pairs[n + 1]
                    val (point, angle) = triangulate(a, p, b, q) ?: continue
                    for ((photo, feature) in listOf(i to p, j to q)) if (angle > angles[photo][feature]) {
                        angles[photo][feature] = angle.toFloat()
                        for (c in 0..2) points[photo][feature * 3 + c] = point[c].toFloat()
                    }
                }
            }
            progress(i + 1, photos.size)
        }
        return RoomMap(photos.mapIndexed { i, p -> MapFrame(p.id, p.mapFromCamera, p.k, p.features, points[i]) })
    }

    companion object {
        /** Increase when a stored capture would produce a better map if processed again. */
        const val VERSION = 4
        const val LINK_WINDOW = 3
        const val PROBES = 10
        private const val MIN_VOTES = 2
        const val STRONG = 100
        const val WINDOW = 10
        private const val LINK_POINTS = 40
        const val MAX_REVISITS = 10
        const val MAX_REVISIT_ROTATION = 45.0
        const val MIN_BASELINE = 0.10
        const val MAX_BASELINE = 1.5
        const val MAX_ROTATION = 60.0
        const val MIN_MATCHES = 15
        const val MIN_ANGLE = 1.5
        const val MAX_REPROJECTION = 4.0
        const val MAX_DEPTH = 8.0

        /** Do the matches of two consecutive photos fit the poses ARCore gave them? No matches means no proof. */
        internal fun consistent(a: Photo, b: Photo, pairs: IntArray): Boolean {
            val n = pairs.size / 2
            if (n < MIN_MATCHES) return false
            val good = agreeing(a, b, pairs)
            return good >= MIN_MATCHES && good * 2 >= n
        }

        internal fun agreeing(a: Photo, b: Photo, pairs: IntArray): Int {
            val n = pairs.size / 2
            val fromA = b.mapFromCamera.inverse().compose(a.mapFromCamera)
            val baseline = norm(fromA.t)
            // Nothing closer than 35 cm: beyond the turn, a point can only slide this far.
            val slide = 10 + b.k.fx * baseline / 0.35
            var good = 0
            for (m in 0 until n) {
                val u = ray(a.k, a.features.x(pairs[m * 2]), a.features.y(pairs[m * 2]))
                val x = b.features.x(pairs[m * 2 + 1]); val y = b.features.y(pairs[m * 2 + 1])
                val far = project(b.k, fromA.rotate(u)) ?: continue
                if (hypot(far[0] - x, far[1] - y) > slide) continue
                if (baseline > 0.04) {
                    val near = project(b.k, fromA.apply(DoubleArray(3) { u[it] * 0.5 })) ?: continue
                    val dx = far[0] - near[0]; val dy = far[1] - near[1]; val length = hypot(dx, dy)
                    if (length > 3 && abs(dx * (y - near[1]) - dy * (x - near[0])) / length > 10) continue
                }
                good++
            }
            return good
        }

        /**
         * Later photos worth comparing with photo [i]: the next ones plus those that look the same way after going
         * around, so the end of the walk is tied to its beginning and the floor and ceiling laps to the middle one.
         */
        internal fun partners(poses: List<RigidPose>, i: Int): List<Int> {
            val usable = (i + 1..poses.lastIndex).filter { distance(poses[i].t, poses[it].t) in MIN_BASELINE..MAX_BASELINE }
            val near = usable.filter { it - i <= WINDOW && poses[i].angleDegreesTo(poses[it]) <= MAX_ROTATION }
            val again = usable.filter { it - i > WINDOW }.map { it to poses[i].angleDegreesTo(poses[it]) }
                .filter { it.second <= MAX_REVISIT_ROTATION }.sortedBy { it.second }.take(MAX_REVISITS).map { it.first }
            return near + again
        }

        /** Midpoint of both viewing rays plus their angle in degrees, or null when the geometry is unreliable. */
        internal fun triangulate(a: Photo, p: Int, b: Photo, q: Int): Pair<DoubleArray, Double>? {
            val u = a.mapFromCamera.rotate(ray(a.k, a.features.x(p), a.features.y(p)))
            val v = b.mapFromCamera.rotate(ray(b.k, b.features.x(q), b.features.y(q)))
            val angle = Math.toDegrees(acos((dot(u, v) / norm(u) / norm(v)).coerceIn(-1.0, 1.0)))
            if (angle < MIN_ANGLE) return null
            val w = DoubleArray(3) { a.mapFromCamera.t[it] - b.mapFromCamera.t[it] }
            val uu = dot(u, u); val uv = dot(u, v); val vv = dot(v, v); val uw = dot(u, w); val vw = dot(v, w)
            val d = uu * vv - uv * uv
            if (abs(d) < 1e-12) return null
            val s = (uv * vw - vv * uw) / d
            val t = (uu * vw - uv * uw) / d
            if (s !in 0.1..MAX_DEPTH || t !in 0.1..MAX_DEPTH) return null
            val x = DoubleArray(3) { (a.mapFromCamera.t[it] + s * u[it] + b.mapFromCamera.t[it] + t * v[it]) / 2 }
            for ((photo, f) in listOf(a to p, b to q)) {
                val e = project(photo.k, photo.mapFromCamera.inverse().apply(x)) ?: return null
                if (hypot(e[0] - photo.features.x(f), e[1] - photo.features.y(f)) > MAX_REPROJECTION) return null
            }
            return x to angle
        }
    }
}
