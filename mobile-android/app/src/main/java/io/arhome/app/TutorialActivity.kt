package io.arhome.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.arhome.finder.Coverage
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** How to map a room, in six short animated steps. */
class TutorialActivity : Activity() {
    private class Step(val title: String, val text: String)

    private val steps = listOf(
        Step("Ponte en el centro", "Con luz y las puertas de los armarios cerradas. Ve girando mientras das pasitos en un círculo pequeño, con el móvil en vertical."),
        Step("Un pasito de lado", "Si solo giras, el móvil ve el cajón pero no sabe a qué distancia está. Al mirarlo desde dos sitios, sí."),
        Step("Para un instante", "Muévete, para, muévete, para. La foto se hace sola cuando el móvil está quieto; si vas rápido sale movida."),
        Step("Dos filas", "Primero mirando al frente y luego hacia abajo, donde están los cajones. Evita el techo y las paredes lisas: ahí el móvil se pierde."),
        Step("Sigue desde el marco", "Los bordes de tu última foto se quedan pegados en su sitio. Avanza sin que salgan de la pantalla. Si el móvil se pierde, te dice hacia dónde girar para volver."),
        Step("Une los recuadros", "Arriba, lo de enfrente; abajo, el suelo. Verde está bien y ámbar pide un pasito de lado. En los de abajo, sube un poco el móvil para unirlos con los de arriba."),
    )
    private var index = 0
    private lateinit var drawing: TutorialView
    private lateinit var rings: OverlayView
    private lateinit var title: TextView
    private lateinit var body: TextView
    private lateinit var counter: TextView
    private lateinit var next: Button
    private lateinit var back: Button

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        index = state?.getInt(STEP) ?: intent.getIntExtra(STEP, 0)
        val root = column(20).apply { setBackgroundColor(PAPER) }
        counter = label("", 15f, MUTED); root.put(counter)
        val stage = FrameLayout(this).apply { background = box(0xFF101820.toInt(), 18); clipToOutline = true }
        drawing = TutorialView(this); rings = OverlayView(this).apply { gridCenter = .5f }
        stage.addView(drawing); stage.addView(rings)
        root.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12) })
        title = label("", 24f, bold = true); root.put(title, 18)
        body = label("", 17f, INK).apply { minLines = 4 }; root.put(body, 6)
        val buttons = row()
        back = action("Atrás", false) { show(index - 1) }
        next = action("") { if (index < steps.lastIndex) show(index + 1) else done() }
        buttons.put(back, weight = 1f)
        buttons.addView(View(this), LinearLayout.LayoutParams(dp(10), 1))
        buttons.put(next, weight = 2f)
        root.put(buttons, 14)
        root.keepClearOfBars()
        setContentView(root)
        lightBars()
        show(index)
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt(STEP, index) }

    private fun show(step: Int) {
        index = step.coerceIn(0, steps.lastIndex)
        counter.text = "Cómo mapear · ${index + 1} de ${steps.size}"
        title.text = steps[index].title
        body.text = steps[index].text
        back.visibility = if (index == 0) View.GONE else View.VISIBLE
        next.text = when { index < steps.lastIndex -> "Siguiente"; roomId() != null -> "Empezar a mapear"; else -> "Entendido" }
        drawing.step = index
        drawing.contentDescription = steps[index].text
        drawing.started = SystemClock.uptimeMillis()
        rings.visibility = if (index == RINGS) View.VISIBLE else View.GONE
        drawing.onTick = { t -> if (index == RINGS) animateRings(t) }
        drawing.invalidate()
    }

    /** The same grid as the camera screen, filled by a pretend walk. */
    private fun animateRings(t: Float) {
        val walk = (t / 14f % 1.15f).coerceAtMost(1f) * 2
        val row = walk.toInt().coerceAtMost(1); val at = (if (walk >= 2f) 1f else walk - row) * Coverage.COLUMNS
        val tied = BooleanArray(Coverage.COLUMNS) { row == 1 && it < at - 1.2f }
        rings.coverage = Coverage.State(Coverage.REQUIRED.associateWith { lap ->
            List(Coverage.COLUMNS) { c ->
                val age = if (lap.ordinal < row) 99f else if (lap.ordinal > row) -1f else at - c
                when { age < 0 -> Coverage.Box.EMPTY; age < .6f -> Coverage.Box.FLAT; !tied[c] -> Coverage.Box.LOOSE; else -> Coverage.Box.DONE }
            }
        }, tied)
        // Raises the phone a little at each box of the lower row, which is what ties it to the one above.
        val lift = if (row == 1) 22 * (.5 - .5 * cos(at * 2 * PI)) else 0.0
        rings.heading = Coverage.turn(0.0, at * 2 * PI / Coverage.COLUMNS) to Coverage.REQUIRED[row].pitch + lift
        rings.invalidate()
    }

    private fun roomId() = intent.getStringExtra(ROOM)

    private fun done() {
        preferences(this).edit().putBoolean(SEEN, true).apply()
        roomId()?.let { startActivity(ArActivity.intent(this, ArActivity.MAP, RoomStore(this).room(it))) }
        finish()
    }

    companion object {
        private const val ROOM = "room"
        private const val STEP = "step"
        private const val SEEN = "tutorialSeen"
        private const val RINGS = 5
        private fun preferences(context: Context) = context.getSharedPreferences("app", Context.MODE_PRIVATE)
        fun seen(context: Context) = preferences(context).getBoolean(SEEN, false)
        fun intent(context: Context, room: Room? = null, step: Int = 0): Intent =
            Intent(context, TutorialActivity::class.java).putExtra(ROOM, room?.id).putExtra(STEP, step)
    }
}

class TutorialView(context: Context) : View(context) {
    var step = 0
    var started = SystemClock.uptimeMillis()
    var onTick: (Float) -> Unit = {}
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true; textSize = 16 * d }

    override fun onDraw(c: Canvas) {
        val t = (SystemClock.uptimeMillis() - started) / 1000f
        onTick(t)
        when (step) { 0 -> center(c, t); 1 -> parallax(c, t); 2 -> pause(c, t); 3 -> laps(c, t); 4 -> strip(c, t) }
        if (isShown) postInvalidateDelayed(33)
    }

    private fun fill(color: Int) { p.style = Paint.Style.FILL; p.color = color }
    private fun line(color: Int, width: Float) { p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = width * d; p.strokeCap = Paint.Cap.ROUND }

    /** View cone from a point towards [angle] (radians, 0 right, PI/2 down). */
    private fun cone(c: Canvas, x: Float, y: Float, angle: Float, length: Float, half: Float, color: Int) {
        fill(color)
        c.drawPath(Path().apply {
            moveTo(x, y); lineTo(x + cos(angle - half) * length, y + sin(angle - half) * length)
            lineTo(x + cos(angle + half) * length, y + sin(angle + half) * length); close()
        }, p)
    }

    private fun say(c: Canvas, value: String, x: Float, y: Float, color: Int = Color.WHITE) { words.color = color; c.drawText(value, x, y, words) }

    /** Room from above: small circle of steps, looking outwards. */
    private fun center(c: Canvas, t: Float) {
        val cx = width / 2f; val cy = height / 2f; val s = min(width, height) * .40f
        line(0xFF8FA3B0.toInt(), 5f); c.drawRect(cx - s, cy - s, cx + s, cy + s, p)
        fill(0xFF33475A.toInt())
        c.drawRect(cx - s + 6 * d, cy - s + 6 * d, cx + s * .1f, cy - s * .72f, p)      // wardrobe
        c.drawRect(cx + s * .55f, cy - s * .4f, cx + s - 6 * d, cy + s * .6f, p)        // bed
        c.drawRect(cx - s + 6 * d, cy + s * .2f, cx - s * .72f, cy + s - 6 * d, p)      // dresser
        val orbit = s * .2f; val turn = t / 9f; val a = (turn * 2 * PI).toFloat() - (PI / 2).toFloat()
        line(0x88FFFFFF.toInt(), 1.5f); c.drawCircle(cx, cy, orbit, p)
        for (i in 0 until 14) {
            val b = (i / 14f * 2 * PI).toFloat() - (PI / 2).toFloat()
            if (turn >= 1f || i / 14f < turn) { fill(OverlayView.GREEN); c.drawCircle(cx + cos(b) * s * .62f, cy + sin(b) * s * .62f, 5 * d, p) }
        }
        val x = cx + cos(a) * orbit; val y = cy + sin(a) * orbit
        cone(c, x, y, a, s * .66f, .42f, 0x55FFB020)
        fill(Color.WHITE); c.drawCircle(x, y, 9 * d, p)
    }

    private fun parallax(c: Canvas, t: Float) {
        val sway = sin(t * 1.6f)
        for (good in listOf(false, true)) {
            val cx = width * (if (good) .74f else .26f); val top = height * .24f; val y = height * .72f
            fill(0xFF33475A.toInt()); c.drawRoundRect(RectF(cx - 44 * d, top - 26 * d, cx + 44 * d, top + 20 * d), 5 * d, 5 * d, p)
            fill(Color.WHITE); c.drawCircle(cx, top + 6 * d, 4 * d, p)
            if (good) {
                val x = cx + sway * 34 * d
                for (side in listOf(-34f, 34f)) { line(0x9935D07F.toInt(), 2.5f); c.drawLine(cx + side * d, y, cx, top + 6 * d, p) }
                line(0x88FFFFFF.toInt(), 2f); c.drawLine(cx - 34 * d, y + 20 * d, cx + 34 * d, y + 20 * d, p)
                fill(Color.WHITE); c.drawCircle(x, y, 9 * d, p)
                say(c, "Con pasito", cx, y + 52 * d, OverlayView.GREEN); say(c, "sabe la distancia", cx, y + 74 * d)
            } else {
                cone(c, cx, y, (-PI / 2).toFloat() + sway * .35f, y - top + 10 * d, .22f, 0x44FF6B5E)
                fill(Color.WHITE); c.drawCircle(cx, y, 9 * d, p)
                say(c, "Solo girar", cx, y + 52 * d, 0xFFFF8A7E.toInt()); say(c, "no la sabe", cx, y + 74 * d)
            }
        }
    }

    /** Move, stop, photo; four stops and start again. */
    private fun pause(c: Canvas, t: Float) {
        val stops = 4; val cycle = 1.8f; val n = (t / cycle).toInt() % stops; val phase = t / cycle % 1f
        val y = height * .42f; val left = width * .16f; val gap = width * .68f / (stops - 1)
        val glide = (phase / .45f).coerceAtMost(1f).let { it * it * (3 - 2 * it) }
        val x = left + if (n == 0) 0f else (n - 1 + glide) * gap
        line(0x66FFFFFF, 2f); c.drawLine(left, y + 78 * d, left + gap * (stops - 1), y + 78 * d, p)
        for (i in 0 until stops) {
            val taken = i < n || (i == n && phase > .62f)
            fill(if (taken) OverlayView.GREEN else 0x66FFFFFF); c.drawCircle(left + i * gap, y + 78 * d, 7 * d, p)
        }
        val still = phase > .45f || n == 0
        fill(Color.WHITE); c.drawRoundRect(RectF(x - 24 * d, y - 46 * d, x + 24 * d, y + 46 * d), 8 * d, 8 * d, p)
        fill(if (phase in .62f..0.72f) Color.WHITE else 0xFF33475A.toInt()); c.drawRoundRect(RectF(x - 19 * d, y - 38 * d, x + 19 * d, y + 38 * d), 4 * d, 4 * d, p)
        say(c, if (!still) "Despacio…" else if (phase > .62f) "Foto" else "Quieto", width / 2f, height * .82f, if (still) OverlayView.GREEN else OverlayView.AMBER)
    }

    /** The last photo stays in the room while the view moves on, then the next one starts from its edge. */
    private fun strip(c: Canvas, t: Float) {
        val phase = (t / 5f) % 1f; val go = (phase / .7f).coerceAtMost(1f).let { it * it * (3 - 2 * it) }
        val w = width * .46f; val h = height * .6f; val top = height * .1f; val shift = go * w * .55f
        val x = width / 2f - w / 2
        c.save(); c.clipRect(x, top, x + w, top + h)
        fill(0xFF1E2C3A.toInt()); c.drawRect(x, top, x + w, top + h, p)
        // Kitchen row that slides as the phone turns right.
        for (i in -1..4) {
            val left = x + i * w * .5f - shift
            fill(if (i % 2 == 0) 0xFF4A637A.toInt() else 0xFF3A4F63.toInt()); c.drawRect(left + 3 * d, top + h * .3f, left + w * .5f - 3 * d, top + h * .92f, p)
            fill(Color.WHITE); c.drawCircle(left + w * .42f, top + h * .6f, 3 * d, p)
        }
        line(OverlayView.GREEN, 12f); p.alpha = 150; c.drawRect(x - shift + 6 * d, top + 6 * d, x + w - shift - 6 * d, top + h - 6 * d, p); p.alpha = 255
        c.restore()
        line(Color.WHITE, 4f); c.drawRoundRect(RectF(x, top, x + w, top + h), 10 * d, 10 * d, p)
        say(c, if (phase > .78f) "Foto nueva, bien unida" else "Última foto: sigue desde aquí", width / 2f, height * .82f, if (phase > .78f) OverlayView.GREEN else Color.WHITE)
    }

    /** Side view of a person tilting the phone. */
    private fun laps(c: Canvas, t: Float) {
        val n = (t / 2.6f).toInt() % 2
        val tilt = listOf(0f, .78f)[n]
        val floor = height * .84f; val x = width * .30f; val tall = height * .5f; val hand = floor - tall * .74f
        line(0xFF8FA3B0.toInt(), 4f); c.drawLine(width * .08f, floor, width * .92f, floor, p); c.drawLine(width * .92f, floor, width * .92f, height * .12f, p)
        c.drawLine(width * .08f, height * .12f, width * .92f, height * .12f, p)
        fill(0xFF33475A.toInt()); c.drawRect(width * .72f, floor - tall * .5f, width * .91f, floor, p)
        line(0xFF8FA3B0.toInt(), 2f); for (i in 1..2) c.drawLine(width * .72f, floor - tall * .5f * i / 3, width * .91f, floor - tall * .5f * i / 3, p)
        val px = x + 40 * d
        cone(c, px, hand, tilt, width * .42f, .46f, 0x55FFB020)
        line(Color.WHITE, 7f)
        c.drawLine(x, floor - tall * .8f, x, floor - tall * .36f, p)
        c.drawLine(x, floor - tall * .36f, x - 14 * d, floor, p); c.drawLine(x, floor - tall * .36f, x + 14 * d, floor, p)
        c.drawLine(x, floor - tall * .7f, px, hand, p)
        fill(Color.WHITE); c.drawCircle(x, floor - tall * .92f, 13 * d, p)
        c.save(); c.rotate(Math.toDegrees(tilt.toDouble()).toFloat(), px, hand)
        fill(OverlayView.AMBER); c.drawRoundRect(RectF(px - 4 * d, hand - 17 * d, px + 4 * d, hand + 17 * d), 3 * d, 3 * d, p); c.restore()
        say(c, listOf("1 · Al frente", "2 · Hacia abajo")[n], width / 2f, height * .94f, OverlayView.AMBER)
    }
}
