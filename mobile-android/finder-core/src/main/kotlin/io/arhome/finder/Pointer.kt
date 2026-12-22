package io.arhome.finder

import kotlin.math.abs
import kotlin.math.atan2

/** Target seen from the current view. [x],[y] in pixels when [onScreen]; otherwise [angle] (0 right, PI/2 down) leads to it. */
class Pointer(val onScreen: Boolean, val x: Float, val y: Float, val angle: Float, val meters: Double, val arrived: Boolean,
    val inFront: Boolean = true) {
    companion object {
        /** Projects a point in session coordinates with ARCore's column-major view and projection matrices. */
        fun of(view: FloatArray, projection: FloatArray, p: DoubleArray, width: Int, height: Int): Pointer {
            fun row(m: FloatArray, r: Int, x: DoubleArray) = m[r] * x[0] + m[4 + r] * x[1] + m[8 + r] * x[2] + m[12 + r]
            val c = DoubleArray(3) { row(view, it, p) }
            val w = row(projection, 3, c)
            val meters = norm(c)
            val nx = row(projection, 0, c) / w; val ny = row(projection, 1, c) / w
            val visible = c[2] < -0.05 && abs(nx) < .95 && abs(ny) < .95
            return Pointer(visible, ((nx + 1) / 2 * width).toFloat(), ((1 - ny) / 2 * height).toFloat(),
                atan2(-c[1], c[0]).toFloat(), meters, visible && abs(nx) < .6 && abs(ny) < .6 && meters < 1.3, c[2] < -0.05)
        }
    }
}
