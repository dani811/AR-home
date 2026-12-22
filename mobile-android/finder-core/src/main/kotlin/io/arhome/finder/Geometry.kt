package io.arhome.finder

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Rigid transform "target from source": p' = r * p + t. Metres, row-major rotation. */
class RigidPose(val r: DoubleArray, val t: DoubleArray) {
    init { require(r.size == 9 && t.size == 3) }

    fun apply(p: DoubleArray) = DoubleArray(3) { r[it * 3] * p[0] + r[it * 3 + 1] * p[1] + r[it * 3 + 2] * p[2] + t[it] }

    fun rotate(p: DoubleArray) = DoubleArray(3) { r[it * 3] * p[0] + r[it * 3 + 1] * p[1] + r[it * 3 + 2] * p[2] }

    fun compose(o: RigidPose) = RigidPose(multiply(r, o.r), apply(o.t))

    fun inverse(): RigidPose {
        val rt = transpose(r)
        return RigidPose(rt, DoubleArray(3) { -(rt[it * 3] * t[0] + rt[it * 3 + 1] * t[1] + rt[it * 3 + 2] * t[2]) })
    }

    fun angleDegreesTo(o: RigidPose): Double {
        var trace = 0.0
        for (i in 0 until 9) trace += r[i] * o.r[i]
        return Math.toDegrees(acos(((trace - 1) / 2).coerceIn(-1.0, 1.0)))
    }

    companion object {
        val IDENTITY = RigidPose(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0), DoubleArray(3))

        /** ARCore order: x, y, z, w. */
        fun of(translation: FloatArray, q: FloatArray): RigidPose {
            val n = sqrt(q.sumOf { it.toDouble() * it })
            require(n > 1e-6) { "Invalid quaternion" }
            val x = q[0] / n; val y = q[1] / n; val z = q[2] / n; val w = q[3] / n
            return RigidPose(
                doubleArrayOf(
                    1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
                    2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
                    2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
                ),
                DoubleArray(3) { translation[it].toDouble() },
            )
        }

        /** Rodrigues formula. */
        fun rotation(v: DoubleArray): DoubleArray {
            val a = norm(v)
            if (a < 1e-12) return IDENTITY.r.copyOf()
            val x = v[0] / a; val y = v[1] / a; val z = v[2] / a
            val c = cos(a); val s = sin(a); val k = 1 - c
            return doubleArrayOf(
                c + x * x * k, x * y * k - z * s, x * z * k + y * s,
                y * x * k + z * s, c + y * y * k, y * z * k - x * s,
                z * x * k - y * s, z * y * k + x * s, c + z * z * k,
            )
        }
    }
}

/** Pinhole calibration of the unrotated CPU camera image, in pixels. */
data class Intrinsics(val fx: Double, val fy: Double, val cx: Double, val cy: Double)

internal fun multiply(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
    val row = i / 3 * 3; val col = i % 3
    a[row] * b[col] + a[row + 1] * b[col + 3] + a[row + 2] * b[col + 6]
}

internal fun transpose(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])
internal fun norm(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
internal fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
fun distance(a: DoubleArray, b: DoubleArray) = norm(DoubleArray(3) { a[it] - b[it] })

/**
 * Pixel of a point already expressed in an ARCore camera frame (+X right, +Y up, -Z forward),
 * or null when it is behind the camera. Image y grows downwards.
 */
internal fun project(k: Intrinsics, c: DoubleArray): DoubleArray? {
    val z = -c[2]
    if (z < 0.05) return null
    return doubleArrayOf(k.cx + k.fx * c[0] / z, k.cy - k.fy * c[1] / z)
}

/** Unit-depth viewing ray in the ARCore camera frame. */
internal fun ray(k: Intrinsics, x: Double, y: Double) = doubleArrayOf((x - k.cx) / k.fx, -(y - k.cy) / k.fy, -1.0)

/** Solves a symmetric positive definite 6x6 system in place; null when it is degenerate. */
internal fun solve6(h: Array<DoubleArray>, g: DoubleArray): DoubleArray? {
    val a = Array(6) { i -> DoubleArray(7) { j -> if (j < 6) h[i][j] else g[i] } }
    for (c in 0 until 6) {
        val p = (c until 6).maxByOrNull { abs(a[it][c]) }!!
        if (abs(a[p][c]) < 1e-12) return null
        val swap = a[c]; a[c] = a[p]; a[p] = swap
        for (i in 0 until 6) if (i != c) {
            val f = a[i][c] / a[c][c]
            for (j in c until 7) a[i][j] -= f * a[c][j]
        }
    }
    return DoubleArray(6) { a[it][6] / a[it][it] }
}
