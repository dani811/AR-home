package io.arhome.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.View
import com.google.ar.core.Frame
import com.google.ar.core.Session
import io.arhome.finder.Coverage
import io.arhome.finder.Pointer
import io.arhome.localizer.rendering.CameraBackgroundRenderer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Camera image plus one callback per ARCore frame, on the render thread. */
class ArCameraView(context: Context, private val session: Session, private val onFrame: (Frame, Int, Int) -> Unit,
    private val onError: (Exception) -> Unit) : GLSurfaceView(context), GLSurfaceView.Renderer {
    private val background = CameraBackgroundRenderer()
    private var w = 1
    private var h = 1

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = background.create(session)

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width; h = height
        GLES20.glViewport(0, 0, width, height)
        session.setDisplayGeometry(display?.rotation ?: 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        try {
            val frame = session.update()
            if (frame.timestamp == 0L) return
            background.draw(frame)
            onFrame(frame, w, h)
        } catch (e: Exception) { onError(e) }
    }
}

class OverlayView(context: Context) : View(context) {
    var crosshair = false
    var coverage: Coverage.State? = null
    var heading: Pair<Double, Double>? = null
    /** End of the last stretch; [ghostCorners] is where it belongs on screen, in image corner order. */
    var ghost: Bitmap? = null
    var ghostCorners: FloatArray? = null
    var searching = false
    var fit: Fit? = null
    /** Box to do next. */
    var target: Coverage.Cell? = null
    /** Degrees to the right and up to the last good photo when it is out of sight, or null. */
    var turnToGuide: Pair<Double, Double>? = null
    /** Vertical centre of the grid, as a fraction of the height; null leaves room for the button below. */
    var gridCenter: Float? = null
    var pointer: Pointer? = null
    var label = ""
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 20 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true
        setShadowLayer(6 * d, 0f, 0f, Color.BLACK)
    }

    private val small = Paint(text).apply { textSize = 13 * d }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val turn = turnToGuide.takeIf { searching }
        if (turn == null) drawGhost(canvas) else {
            canvas.drawColor(0x55000000)
            val degrees = kotlin.math.hypot(turn.first, turn.second)
            canvas.drawText("Gira ${(degrees / 5).toInt() * 5}°", cx, height * .46f, text)
            arrow(canvas, cx, height * .56f, Math.toDegrees(atan2(-turn.second, turn.first)).toFloat(), 1.6f, AMBER)
        }
        if (crosshair) {
            for ((color, stroke) in listOf(Color.BLACK to 6f, Color.WHITE to 3f)) {
                paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = stroke * d
                canvas.drawCircle(cx, cy, 22 * d, paint)
                canvas.drawLine(cx - 34 * d, cy, cx - 12 * d, cy, paint); canvas.drawLine(cx + 12 * d, cy, cx + 34 * d, cy, paint)
                canvas.drawLine(cx, cy - 34 * d, cx, cy - 12 * d, paint); canvas.drawLine(cx, cy + 12 * d, cx, cy + 34 * d, paint)
            }
        }
        if (!searching) coverage?.let { drawGrid(canvas, it) }
        pointer?.let { p ->
            val color = if (p.arrived) GREEN else AMBER
            val distance = if (p.meters < 1) "${(p.meters * 100).toInt()} cm" else "%.1f m".format(p.meters)
            if (p.onScreen) {
                val r = (36 + 40 / p.meters.coerceAtLeast(.5)).toFloat() * d
                paint.style = Paint.Style.STROKE
                paint.color = Color.BLACK; paint.strokeWidth = 9 * d; canvas.drawCircle(p.x, p.y, r, paint)
                paint.color = color; paint.strokeWidth = 5 * d; canvas.drawCircle(p.x, p.y, r, paint)
                canvas.drawText("$label · $distance", p.x.coerceIn(90 * d, width - 90 * d), p.y - r - 12 * d, text)
            } else {
                val r = min(width, height) * .36f
                canvas.save(); canvas.translate(cx + cos(p.angle) * r, cy + sin(p.angle) * r)
                canvas.rotate(Math.toDegrees(p.angle.toDouble()).toFloat())
                val arrow = Path().apply {
                    moveTo(44 * d, 0f); lineTo(-10 * d, -36 * d); lineTo(-10 * d, -14 * d); lineTo(-44 * d, -14 * d)
                    lineTo(-44 * d, 14 * d); lineTo(-10 * d, 14 * d); lineTo(-10 * d, 36 * d); close()
                }
                paint.style = Paint.Style.FILL; paint.color = color; canvas.drawPath(arrow, paint)
                paint.style = Paint.Style.STROKE; paint.color = Color.BLACK; paint.strokeWidth = 2 * d; canvas.drawPath(arrow, paint)
                canvas.restore()
                canvas.drawText("$label · $distance", cx, cy, text)
            }
        }
    }

    private fun drawGhost(canvas: Canvas) {
        val image = ghost ?: return; val to = ghostCorners ?: return
        val w = image.width.toFloat(); val h = image.height.toFloat()
        val place = Matrix()
        if (!place.setPolyToPoly(floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h), 0, to, 0, 4)) return
        val good = fit?.enough == true
        val color = if (!searching || good) GREEN else if (fit != null) AMBER else Color.WHITE
        if (searching) canvas.drawColor(0x55000000)
        canvas.save(); canvas.concat(place)
        if (searching) { paint.alpha = 125; canvas.drawBitmap(image, 0f, 0f, paint) }
        // The border strip is what the eye follows to continue from here.
        canvas.clipOutRect(STRIP, STRIP, w - STRIP, h - STRIP)
        paint.alpha = 215; canvas.drawBitmap(image, 0f, 0f, paint); paint.alpha = 255
        canvas.restore()
        val outline = Path().apply { moveTo(to[0], to[1]); for (i in 1..3) lineTo(to[i * 2], to[i * 2 + 1]); close() }
        paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = (if (searching) 5f else 2.5f) * d
        canvas.drawPath(outline, paint)
        if (!searching) return
        val f = fit
        canvas.drawText(if (good) "¡Encaja!" else if (f != null) "Encaja al ${(f.value * 100).toInt()} %" else "Busca esta imagen", width / 2f, height * .56f, text)
        if (f != null && !good) {
            // Camera image is rotated 90 degrees with respect to the portrait screen.
            arrow(canvas, width / 2f, height * .66f, Math.toDegrees(atan2(f.dx, -f.dy)).toFloat(), 1f, AMBER)
        }
    }

    private fun arrow(canvas: Canvas, x: Float, y: Float, degrees: Float, scale: Float, color: Int) {
        canvas.save(); canvas.translate(x, y); canvas.rotate(degrees); canvas.scale(scale, scale)
        paint.style = Paint.Style.FILL; paint.color = color
        canvas.drawPath(Path().apply {
            moveTo(34 * d, 0f); lineTo(-6 * d, -28 * d); lineTo(-6 * d, -11 * d); lineTo(-34 * d, -11 * d)
            lineTo(-34 * d, 11 * d); lineTo(-6 * d, 11 * d); lineTo(-6 * d, 28 * d); close()
        }, paint)
        canvas.restore()
    }

    /** The room unrolled: what is straight ahead above, the floor below, and the user's view always in the middle. */
    private fun drawGrid(canvas: Canvas, state: Coverage.State) {
        val step = min(width / 8.6f, 52 * d); val side = step - 6 * d; val gap = 12 * d
        val panel = side * 2 + gap + 20 * d
        val top = (gridCenter?.let { height * it - panel / 2 } ?: (height - 150 * d - panel)) + 10 * d
        val cx = width / 2f
        val (yaw, pitch) = heading ?: (0.0 to 0.0)
        paint.style = Paint.Style.FILL; paint.color = 0xB3101820.toInt()
        canvas.drawRoundRect(8 * d, top - 10 * d, width - 8 * d, top - 10 * d + panel, 14 * d, 14 * d, paint)
        canvas.save(); canvas.clipRect(12 * d, top - 10 * d, width - 12 * d, top + panel)
        fun rowTop(row: Int) = top + row * (side + gap)
        fun columnX(column: Int) = cx + (Coverage.turn(yaw, Coverage.center(column)) * Coverage.COLUMNS / (2 * Math.PI)).toFloat() * step
        Coverage.REQUIRED.forEachIndexed { row, lap ->
            state.boxes.getValue(lap).forEachIndexed { column, box ->
                val x = columnX(column); val y = rowTop(row)
                val done = state.complete(Coverage.Cell(lap, column))
                val inset = 2 * d
                paint.style = Paint.Style.FILL
                paint.color = when { done -> GREEN; box == Coverage.Box.FLAT -> AMBER; else -> 0x40FFFFFF }
                canvas.drawRoundRect(x - side / 2, y, x + side / 2, y + side, 6 * d, 6 * d, paint)
                if (box == Coverage.Box.LOOSE && !done) {
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = 4 * d; paint.color = GREEN
                    canvas.drawRoundRect(x - side / 2 + inset, y + inset, x + side / 2 - inset, y + side - inset, 5 * d, 5 * d, paint)
                }
                if (target?.lap == lap && target?.column == column) {
                    paint.style = Paint.Style.FILL; paint.color = Color.WHITE; canvas.drawCircle(x, y + side / 2, 5 * d, paint)
                }
            }
        }
        // What holds both rows together.
        for (column in 0 until Coverage.COLUMNS) if (state.tied[column]) {
            paint.style = Paint.Style.FILL; paint.color = GREEN
            val x = columnX(column); canvas.drawRect(x - 5 * d, rowTop(0) + side - d, x + 5 * d, rowTop(1) + d, paint)
        }
        canvas.restore()
        val y = rowTop(0) + side / 2 + ((-pitch / 40).coerceIn(-.25, 1.25) * (side + gap)).toFloat()
        val r = side / 2 + 4 * d
        paint.style = Paint.Style.STROKE
        paint.color = Color.BLACK; paint.strokeWidth = 6 * d; canvas.drawRoundRect(cx - r, y - r, cx + r, y + r, 9 * d, 9 * d, paint)
        paint.color = Color.WHITE; paint.strokeWidth = 3 * d; canvas.drawRoundRect(cx - r, y - r, cx + r, y + r, 9 * d, 9 * d, paint)
        // The box to do may be out of the panel.
        target?.let {
            val turn = Coverage.turn(yaw, Coverage.center(it.column))
            if (kotlin.math.abs(turn) * Coverage.COLUMNS / (2 * Math.PI) * step > width / 2f - side / 2) {
                val right = turn > 0
                arrow(canvas, if (right) width - 26 * d else 26 * d, rowTop(it.lap.ordinal) + side / 2, if (right) 0f else 180f, .5f, Color.WHITE)
            }
        }
    }

    companion object {
        /** Border width in camera pixels: wide enough to recognize what is in it. */
        private const val STRIP = 46f
        const val GREEN = 0xFF35D07F.toInt()
        const val AMBER = 0xFFFFB020.toInt()
    }
}
