package io.arhome.finder

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Moves every photo at once so that all the views of the same place agree, sideways, up and down and at the end of
 * the lap. ARCore drifts a little with every step; without this, the error of the whole walk piles up at its end.
 *
 * Images give directions but not sizes, so the distances ARCore measured between consecutive photos are kept as a
 * soft rule. Some links are set aside: if they do not improve, neither has the map, and nothing is moved.
 */
internal object GlobalAdjustment {
    /** Same points seen by photos [a] and [b], as unit-depth rays: ax, ay, bx, by for each one. */
    class Link(val a: Int, val b: Int, val rays: DoubleArray)
    /** Errors are pixels on the links set aside. [poses] are the original ones when [applied] is false. */
    class Result(val poses: List<RigidPose>, val applied: Boolean, val before: Double, val after: Double)

    /** [step] tells which photos ARCore measured from the one before without losing track. */
    fun solve(poses: List<RigidPose>, links: List<Link>, focal: Double, step: BooleanArray): Result {
        val used = links.filterIndexed { n, _ -> n % RESERVE != RESERVE - 1 }
        val reserved = links.filterIndexed { n, _ -> n % RESERVE == RESERVE - 1 }
        if (poses.size < 5 || reserved.size < 4) return Result(poses, false, Double.NaN, Double.NaN)
        val before = error(poses, reserved, focal)
        val trial = run(poses, used, focal, step)
        val after = error(trial, reserved, focal)
        if (!(after < before * MIN_GAIN)) return Result(poses, false, before, after)
        return Result(run(poses, links, focal, step), true, before, after)
    }

    /** Mean over links of the median distance, in pixels, between each point and where the other photo says it is. */
    fun error(poses: List<RigidPose>, links: List<Link>, focal: Double): Double = links.map { l ->
        val e = DoubleArray(l.rays.size / 4); residuals(poses[l.a], poses[l.b], l, focal, e)
        e.map(::abs).sorted()[e.size / 2]
    }.average()

    private fun run(start: List<RigidPose>, links: List<Link>, focal: Double, step: BooleanArray): List<RigidPose> {
        val n = start.size * 6
        var poses = start
        val measured = Array(start.size) { i -> if (i > 0 && step[i]) start[i - 1].inverse().compose(start[i]) else null }
        val support = IntArray(start.size).also { for (l in links) { it[l.a]++; it[l.b]++ } }
        for (scale in SCALES_PX) {
            val h = Array(n) { DoubleArray(n) }; val g = DoubleArray(n)
            for (l in links) {
                val m = l.rays.size / 4
                val e = DoubleArray(m); residuals(poses[l.a], poses[l.b], l, focal, e)
                val weights = DoubleArray(m) { 1 / (1 + (e[it] / scale) * (e[it] / scale)) / (PIXEL_SIGMA * PIXEL_SIGMA) }
                val slopes = Array(12) { c ->
                    val moved = DoubleArray(m)
                    residuals(if (c < 6) nudge(poses[l.a], c, DELTA) else poses[l.a], if (c < 6) poses[l.b] else nudge(poses[l.b], c - 6, DELTA), l, focal, moved)
                    DoubleArray(m) { (moved[it] - e[it]) / DELTA }
                }
                accumulate(h, g, l.a, l.b, slopes, e, weights)
            }
            for (i in 1 until start.size) {
                val m = measured[i] ?: continue
                val e = difference(poses[i - 1], poses[i], m)
                val move = STEP_METERS + STEP_DRIFT * norm(m.t)
                val weights = DoubleArray(6) { if (it < 3) 1 / (STEP_RADIANS * STEP_RADIANS) else 1 / (move * move) }
                // A step the images clearly deny was ARCore finding its place again, not a real movement.
                val doubt = 1 / (1 + (0 until 6).sumOf { weights[it] * e[it] * e[it] } / (STEP_TRUST * STEP_TRUST))
                for (c in 0 until 6) weights[c] *= doubt
                val slopes = Array(12) { c ->
                    val moved = difference(if (c < 6) nudge(poses[i - 1], c, DELTA) else poses[i - 1], if (c < 6) poses[i] else nudge(poses[i], c - 6, DELTA), m)
                    DoubleArray(6) { (moved[it] - e[it]) / DELTA }
                }
                accumulate(h, g, i - 1, i, slopes, e, weights)
            }
            // Weak tie to the starting place: holds the whole map still. Stronger for photos with few links, because
            // one or two directions alone let a photo slide.
            for (i in start.indices) {
                val e = offset(poses[i], start[i])
                for (c in 0 until 6) {
                    val sigma = if (support[i] < WELL_LINKED) (if (c < 3) FEW_RADIANS else FEW_METERS) else if (c < 3) HOLD_RADIANS else HOLD_METERS
                    val w = 1 / (sigma * sigma)
                    h[i * 6 + c][i * 6 + c] += w; g[i * 6 + c] -= w * e[c]
                }
            }
            val x = cholesky(h, g) ?: return poses
            poses = poses.mapIndexed { i, p -> moved(p, DoubleArray(6) { x[i * 6 + it].coerceIn(-MAX_STEP, MAX_STEP) }) }
        }
        return poses
    }

    /** Lower triangle only. */
    private fun accumulate(h: Array<DoubleArray>, g: DoubleArray, a: Int, b: Int, slopes: Array<DoubleArray>, e: DoubleArray, w: DoubleArray) {
        fun at(c: Int) = if (c < 6) a * 6 + c else b * 6 + c - 6
        for (c in 0 until 12) {
            val s = slopes[c]
            for (m in e.indices) g[at(c)] -= w[m] * s[m] * e[m]
            for (d in 0 until 12) if (at(d) <= at(c)) {
                var sum = 0.0
                for (m in e.indices) sum += w[m] * s[m] * slopes[d][m]
                h[at(c)][at(d)] += sum
            }
        }
    }

    /** Rotation about the camera itself and displacement, both in map axes. */
    private fun moved(p: RigidPose, d: DoubleArray) =
        RigidPose(multiply(RigidPose.rotation(doubleArrayOf(d[0], d[1], d[2])), p.r), DoubleArray(3) { p.t[it] + d[3 + it] })

    private fun nudge(p: RigidPose, c: Int, amount: Double) = moved(p, DoubleArray(6) { if (it == c) amount else 0.0 })

    /** Small rotation and displacement from [q] to [p], in map axes. */
    private fun offset(p: RigidPose, q: RigidPose): DoubleArray = small(multiply(p.r, transpose(q.r))) + DoubleArray(3) { p.t[it] - q.t[it] }

    private fun difference(a: RigidPose, b: RigidPose, measured: RigidPose): DoubleArray {
        val now = a.inverse().compose(b)
        return small(multiply(now.r, transpose(measured.r))) + DoubleArray(3) { now.t[it] - measured.t[it] }
    }

    private fun small(r: DoubleArray) = doubleArrayOf((r[7] - r[5]) / 2, (r[2] - r[6]) / 2, (r[3] - r[1]) / 2)

    /** Sampson distance in pixels of each pair to the geometry the two poses imply. */
    private fun residuals(a: RigidPose, b: RigidPose, l: Link, focal: Double, out: DoubleArray) {
        val r = multiply(transpose(b.r), a.r)
        val d = b.inverse().rotate(DoubleArray(3) { a.t[it] - b.t[it] })
        val s = maxOf(norm(d), 0.05); val x = d[0] / s; val y = d[1] / s; val z = d[2] / s
        val e = multiply(doubleArrayOf(0.0, -z, y, z, 0.0, -x, -y, x, 0.0), r)
        for (n in out.indices) {
            val ax = l.rays[n * 4]; val ay = l.rays[n * 4 + 1]; val bx = l.rays[n * 4 + 2]; val by = l.rays[n * 4 + 3]
            val ea0 = e[0] * ax + e[1] * ay - e[2]; val ea1 = e[3] * ax + e[4] * ay - e[5]; val ea2 = e[6] * ax + e[7] * ay - e[8]
            val eb0 = e[0] * bx + e[3] * by - e[6]; val eb1 = e[1] * bx + e[4] * by - e[7]
            out[n] = focal * (bx * ea0 + by * ea1 - ea2) / sqrt(ea0 * ea0 + ea1 * ea1 + eb0 * eb0 + eb1 * eb1 + 1e-12)
        }
    }

    /** Solves h x = g using the lower triangle of h, which is overwritten. */
    internal fun cholesky(h: Array<DoubleArray>, g: DoubleArray): DoubleArray? {
        val n = g.size
        for (i in 0 until n) {
            val hi = h[i]
            for (j in 0..i) {
                val hj = h[j]; var sum = hi[j]
                for (k in 0 until j) sum -= hi[k] * hj[k]
                if (i == j) { if (sum <= 1e-12) return null; hi[i] = sqrt(sum) } else hi[j] = sum / hj[j]
            }
        }
        val x = g.copyOf()
        for (i in 0 until n) { for (k in 0 until i) x[i] -= h[i][k] * x[k]; x[i] /= h[i][i] }
        for (i in n - 1 downTo 0) { for (k in i + 1 until n) x[i] -= h[k][i] * x[k]; x[i] /= h[i][i] }
        return x
    }

    private const val RESERVE = 5
    private const val MIN_GAIN = 0.95
    private const val PIXEL_SIGMA = 1.5
    private const val DELTA = 1e-5
    private const val MAX_STEP = 0.2
    // What ARCore gets wrong from one photo to the next.
    private const val STEP_RADIANS = 0.004
    private const val STEP_METERS = 0.003
    private const val STEP_DRIFT = 0.02
    private const val STEP_TRUST = 6.0
    private const val HOLD_RADIANS = 0.10
    private const val HOLD_METERS = 0.20
    private const val WELL_LINKED = 3
    private const val FEW_RADIANS = 0.02
    private const val FEW_METERS = 0.03
    /** Tolerant first, so far apart views can meet; strict later, so wrong matches stop counting. */
    private val SCALES_PX = doubleArrayOf(20.0, 20.0, 12.0, 12.0, 8.0, 8.0, 5.0, 5.0, 3.0, 3.0, 3.0, 3.0)
}
