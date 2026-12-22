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

/** Every photo keeps its own points, so no zone of the room can use up a shared budget. */
class RoomMapBuilder(private val engine: XFeatEngine) {
    class Photo(val id: String, val mapFromCamera: RigidPose, val k: Intrinsics, val features: Features)

    fun build(photos: List<Photo>, progress: (Int, Int) -> Unit = { _, _ -> }): RoomMap {
        val points = photos.map { FloatArray(it.features.count * 3) { Float.NaN } }
        val angles = photos.map { FloatArray(it.features.count) }
        for (i in photos.indices) {
            for (j in partners(photos.map { it.mapFromCamera }, i)) {
                val a = photos[i]; val b = photos[j]
                val pairs = engine.match(a.features, b.features)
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
        const val VERSION = 2
        const val WINDOW = 10
        const val MAX_REVISITS = 10
        const val MAX_REVISIT_ROTATION = 45.0
        const val MIN_BASELINE = 0.10
        const val MAX_BASELINE = 1.5
        const val MAX_ROTATION = 60.0
        const val MIN_MATCHES = 15
        const val MIN_ANGLE = 1.5
        const val MAX_REPROJECTION = 4.0
        const val MAX_DEPTH = 8.0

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
