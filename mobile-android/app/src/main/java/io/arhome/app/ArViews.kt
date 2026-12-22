package io.arhome.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.view.View
import com.google.ar.core.Frame
import com.google.ar.core.Session
import io.arhome.finder.Pointer
import io.arhome.localizer.rendering.CameraBackgroundRenderer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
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
    var coverage: IntArray? = null
    var pointer: Pointer? = null
    var label = ""
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 20 * d; textAlign = Paint.Align.CENTER; isFakeBoldText = true
        setShadowLayer(6 * d, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        if (crosshair) {
            for ((color, stroke) in listOf(Color.BLACK to 6f, Color.WHITE to 3f)) {
                paint.style = Paint.Style.STROKE; paint.color = color; paint.strokeWidth = stroke * d
                canvas.drawCircle(cx, cy, 22 * d, paint)
                canvas.drawLine(cx - 34 * d, cy, cx - 12 * d, cy, paint); canvas.drawLine(cx + 12 * d, cy, cx + 34 * d, cy, paint)
                canvas.drawLine(cx, cy - 34 * d, cx, cy - 12 * d, paint); canvas.drawLine(cx, cy + 12 * d, cx, cy + 34 * d, paint)
            }
        }
        coverage?.let { sectors ->
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 9 * d; paint.strokeCap = Paint.Cap.BUTT
            val r = min(width, height) * .17f; val y = height * .62f; val sweep = 360f / sectors.size
            sectors.forEachIndexed { i, state ->
                paint.color = when (state) { 2 -> GREEN; 1 -> AMBER; else -> 0x66FFFFFF }
                canvas.drawArc(cx - r, y - r, cx + r, y + r, 90 + i * sweep + 1.5f, sweep - 3f, false, paint)
            }
        }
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

    companion object {
        const val GREEN = 0xFF35D07F.toInt()
        const val AMBER = 0xFFFFB020.toInt()
    }
}
