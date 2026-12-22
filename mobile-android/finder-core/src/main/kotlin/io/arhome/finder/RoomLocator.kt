package io.arhome.finder

import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import kotlin.math.hypot

/**
 * Single-image estimate. [mapPoints]/[pixels] are flat arrays with every candidate correspondence, including wrong
 * ones: those that disagree with this image alone can still be the right ones once several images are combined.
 */
class Reading(
    val mapFromCamera: RigidPose,
    val inliers: Int,
    val k: Intrinsics,
    val mapPoints: DoubleArray,
    val pixels: DoubleArray,
)

class RoomLocator(private val engine: XFeatEngine, private val map: RoomMap) {
    @Volatile var lastMatches = 0
        private set
    @Volatile var lastInliers = 0
        private set

    fun locate(features: Features, k: Intrinsics): Reading? {
        lastMatches = 0; lastInliers = 0
        val candidates = map.frames.filter { it.pointCount >= MIN_FRAME_POINTS }
            .map { it to engine.match(features, it.features, SHORTLIST_FEATURES).size }
            .sortedByDescending { it.second }.take(SHORTLIST)
        val object3 = ArrayList<Point3>(); val image2 = ArrayList<Point>()
        for ((frame, _) in candidates) {
            val pairs = engine.match(features, frame.features)
            for (n in pairs.indices step 2) if (frame.has(pairs[n + 1])) {
                val p = frame.point(pairs[n + 1])
                object3 += Point3(p[0], p[1], p[2])
                image2 += Point(features.x(pairs[n]), features.y(pairs[n]))
            }
        }
        lastMatches = object3.size
        if (object3.size < MIN_INLIERS) return null
        return solve(object3, image2, k)
    }

    private fun solve(object3: List<Point3>, image2: List<Point>, k: Intrinsics): Reading? {
        val o = MatOfPoint3f().apply { fromList(object3) }
        val i = MatOfPoint2f().apply { fromList(image2) }
        val c = Mat.eye(3, 3, CvType.CV_64F).apply {
            put(0, 0, k.fx); put(1, 1, k.fy); put(0, 2, k.cx); put(1, 2, k.cy)
        }
        val none = MatOfDouble(); val rvec = Mat(); val tvec = Mat(); val inliers = Mat(); val r = Mat()
        try {
            if (!Calib3d.solvePnPRansac(o, i, c, none, rvec, tvec, false, 3000, MAX_ERROR_PX.toFloat(), 0.9999, inliers,
                    Calib3d.SOLVEPNP_AP3P) || inliers.rows() < MIN_INLIERS) return null
            Calib3d.Rodrigues(rvec, r)
            // OpenCV camera is +Y down, +Z forward; ARCore is +Y up, -Z forward.
            val cameraFromMap = RigidPose(
                DoubleArray(9) { r.get(it / 3, it % 3)[0] * AXES[it / 3] },
                DoubleArray(3) { tvec.get(it, 0)[0] * AXES[it] },
            )
            val points = DoubleArray(object3.size * 3); val pixels = DoubleArray(object3.size * 2)
            object3.forEachIndexed { n, p ->
                points[n * 3] = p.x; points[n * 3 + 1] = p.y; points[n * 3 + 2] = p.z
                pixels[n * 2] = image2[n].x; pixels[n * 2 + 1] = image2[n].y
            }
            lastInliers = inliers.rows()
            return Reading(cameraFromMap.inverse(), inliers.rows(), k, points, pixels)
        } finally {
            listOf(o, i, c, none, rvec, tvec, inliers, r).forEach { it.release() }
        }
    }

    companion object {
        private val AXES = doubleArrayOf(1.0, -1.0, -1.0)
        const val SHORTLIST = 8
        const val SHORTLIST_FEATURES = 400
        const val MIN_FRAME_POINTS = 12
        const val MIN_INLIERS = 15
        const val MAX_ERROR_PX = 6.0
    }
}

/** A reading together with the ARCore camera pose of the same image. */
class SessionReading(val sessionFromCamera: RigidPose, val reading: Reading, val timestampNs: Long) {
    val mapFromSession: RigidPose = reading.mapFromCamera.compose(sessionFromCamera.inverse())
}

/** One map-from-session transform that explains the correspondences of several images at once. */
internal object JointAlignment {
    fun refine(start: RigidPose, readings: List<SessionReading>): RigidPose {
        var pose = start.inverse() // session from map
        val cameras = readings.map { it.sessionFromCamera.inverse() }
        for (scale in SCALES_PX) {
            val h = Array(6) { DoubleArray(6) }; val g = DoubleArray(6)
            readings.forEachIndexed { n, item ->
                val cam = cameras[n]; val k = item.reading.k
                val x = item.reading.mapPoints; val z = item.reading.pixels
                for (m in 0 until x.size / 3) {
                    val s = pose.apply(doubleArrayOf(x[m * 3], x[m * 3 + 1], x[m * 3 + 2]))
                    val c = cam.apply(s)
                    val e = project(k, c) ?: continue
                    val du = e[0] - z[m * 2]; val dv = e[1] - z[m * 2 + 1]
                    val error = hypot(du, dv)
                    val weight = 1.0 / (1.0 + (error / scale) * (error / scale)).let { it * it } // Geman-McClure
                    val depth = -c[2]
                    val dx = doubleArrayOf(k.fx / depth, 0.0, k.fx * c[0] / (depth * depth))
                    val dy = doubleArrayOf(0.0, -k.fy / depth, -k.fy * c[1] / (depth * depth))
                    for ((d, residual) in listOf(dx to du, dy to dv)) {
                        // Derivative w.r.t. a small rotation/translation applied in session coordinates.
                        val ds = DoubleArray(3) { d[0] * cam.r[it] + d[1] * cam.r[3 + it] + d[2] * cam.r[6 + it] }
                        val j = doubleArrayOf(s[1] * ds[2] - s[2] * ds[1], s[2] * ds[0] - s[0] * ds[2], s[0] * ds[1] - s[1] * ds[0],
                            ds[0], ds[1], ds[2])
                        for (a in 0 until 6) {
                            g[a] -= weight * j[a] * residual
                            for (b in 0 until 6) h[a][b] += weight * j[a] * j[b]
                        }
                    }
                }
            }
            for (a in 0 until 6) h[a][a] += 1e-6 * h[a][a] + 1e-9
            val step = solve6(h, g) ?: return pose.inverse()
            pose = RigidPose(RigidPose.rotation(step), doubleArrayOf(step[3], step[4], step[5])).compose(pose)
        }
        return pose.inverse()
    }

    /** Correspondences of one reading that a given alignment explains. */
    fun consistent(mapFromSession: RigidPose, item: SessionReading, maxErrorPx: Double): Int {
        val cameraFromMap = item.sessionFromCamera.inverse().compose(mapFromSession.inverse())
        val x = item.reading.mapPoints; val z = item.reading.pixels
        return (0 until x.size / 3).count { m ->
            val e = project(item.reading.k, cameraFromMap.apply(doubleArrayOf(x[m * 3], x[m * 3 + 1], x[m * 3 + 2])))
            e != null && hypot(e[0] - z[m * 2], e[1] - z[m * 2 + 1]) <= maxErrorPx
        }
    }

    /** Starts tolerant, so a rough start can move, and ends strict, so wrong matches stop counting. */
    private val SCALES_PX = doubleArrayOf(30.0, 30.0, 30.0, 25.0, 20.0, 20.0, 15.0, 15.0, 12.0, 12.0, 10.0, 10.0, 10.0, 10.0)
}
