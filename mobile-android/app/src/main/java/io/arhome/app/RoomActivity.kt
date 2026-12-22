package io.arhome.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.Normalizer

class RoomActivity : Activity() {
    private lateinit var room: Room
    private lateinit var status: TextView
    private lateinit var ready: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var score: TextView
    private lateinit var retry: View
    private lateinit var weak: LinearLayout
    private lateinit var exportButton: Button
    private lateinit var exportNote: TextView
    private var query = ""
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable { override fun run() { render(); handler.postDelayed(this, 500) } }
    private var shown: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        room = RoomStore(this).room(intent.getStringExtra(ROOM)!!)
        val root = column(20)
        root.put(label(room.name, 26f, bold = true))
        status = label("", 16f, MUTED); root.put(status, 4)
        retry = root.put(action("Procesar el mapa") { Vision.process(this, room) }, 14)
        ready = column()
        ready.put(action("Guardar un objeto") { startActivity(ArActivity.intent(this, ArActivity.SAVE, room)) }, 16)
        ready.put(field("¿Qué buscas?").apply {
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable) { query = s.toString(); shown = null; render() }
                override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
            })
        }, 16)
        list = column(); ready.put(list, 4)
        score = label("", 15f, MUTED); ready.put(score, 18)
        weak = column(); ready.put(weak, 20)
        root.put(ready)
        exportButton = action("", false) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip").putExtra(Intent.EXTRA_TITLE, if (DiagnosticSession.enabled(this)) "arhome-mapa-diagnostico.zip" else "arhome-mapa.zip"), EXPORT)
        }
        root.put(exportButton, 24)
        exportNote = label("", 14f, MUTED); root.put(exportNote, 4)
        root.put(action("Borrar la habitación", false) {
            AlertDialog.Builder(this).setTitle("¿Borrar ${room.name}?").setMessage("Se borran el mapa, las fotos y los objetos guardados.")
                .setPositiveButton("Borrar") { _, _ -> RoomStore(this).delete(room); finish() }.setNegativeButton("Cancelar", null).show()
        }, 10)
        setContentView(ScrollView(this).apply { setBackgroundColor(PAPER); addView(root); keepClearOfBars() })
        lightBars()
        if (room.hasCapture && (!room.hasMap || room.outdated)) Vision.process(this, room)
    }

    override fun onResume() {
        super.onResume()
        val on = DiagnosticSession.enabled(this)
        exportButton.text = if (on) "Exportar mapa y diagnóstico" else "Exportar el mapa"
        exportNote.text = "El ZIP lleva fotos de tu casa" + if (on) ", los nombres de tus objetos y lo registrado al buscar." +
            room.videoBytes.let { if (it > 0) " También el vídeo del último mapeo: ${it / 1_000_000} MB." else "" } else "."
        shown = null; handler.post(poll)
    }
    override fun onPause() { handler.removeCallbacks(poll); super.onPause() }

    private fun render() {
        val working = Vision.progress(room); val error = Vision.error(room)
        val key = "$working|$error|${room.hasMap}"
        if (key == shown) return
        shown = key
        ready.visibility = if (room.hasMap && working == null) View.VISIBLE else View.GONE
        retry.visibility = if (!room.hasMap && working == null) View.VISIBLE else View.GONE
        status.text = when {
            working != null -> "$working\nPuede tardar un par de minutos. No cierres la app." + if (room.outdated) "\nEstoy mejorando este mapa; tus objetos se conservan." else ""
            error != null -> "No se pudo procesar: $error"
            else -> room.quality?.let { (connected, all) ->
                "$connected de $all fotos útiles." + if (connected * 10 < all * 7)
                    " Pocas para fiarse: conviene repetir el mapa más despacio y dando pasitos de lado." else " Mapa listo."
            }?.plus(if (room.unplaced > 0) " He descartado ${room.unplaced} que no encajaban." else "") ?: ""
        }
        if (!room.hasMap || working != null) return
        list.removeAllViews()
        val items = room.items()
        val found = items.filter { plain(query) in plain(it.name + " " + it.note) }.sortedBy { plain(it.name) }
        if (found.isEmpty()) list.put(label(if (items.isEmpty()) "Aún no has guardado nada en esta habitación." else "No hay nada con ese nombre.", 16f, MUTED), 10)
        for (item in found) {
            val card = column(16).apply {
                background = box(0xFFFFFFFF.toInt())
                setOnClickListener { startActivity(ArActivity.intent(this@RoomActivity, ArActivity.FIND, room, item.id)) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@RoomActivity).setTitle("¿Quitar ${item.name}?")
                        .setPositiveButton("Quitar") { _, _ -> room.remove(item); shown = null; render() }.setNegativeButton("Cancelar", null).show()
                    true
                }
            }
            card.put(label(item.name, 18f, bold = true))
            card.put(label(if (item.note.isEmpty()) "Toca para buscarlo" else item.note, 15f, MUTED), 2)
            list.put(card, 10)
        }
        weak.removeAllViews()
        val photos = room.weakPhotos.take(6)
        if (photos.isNotEmpty()) {
            weak.put(label("Zonas flojas", 18f, bold = true))
            weak.put(label("Aquí hay poco donde fijarse. Si guardas algo cerca, encuadra también lo que haya alrededor.", 15f, MUTED), 2)
            for (line in photos.chunked(3)) {
                val strip = row()
                line.forEach { file ->
                    strip.addView(ImageView(this).apply {
                        val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 2 })
                        if (raw != null) setImageBitmap(Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(90f) }, true))
                        adjustViewBounds = true; contentDescription = "Zona con pocos detalles"
                    }, LinearLayout.LayoutParams(dp(92), LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
                }
                weak.put(strip, 8)
            }
        }
        val trials = room.trials()
        score.text = if (trials.isEmpty()) "Mantén pulsado un objeto para quitarlo." else
            "Pruebas: ${trials.count { it.success }} aciertos de ${trials.size}. Objetivo: 18 de 20."
    }

    private fun plain(s: String) = Normalizer.normalize(s.trim().lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    @Deprecated("Platform document picker")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data
        if (request != EXPORT || result != RESULT_OK || uri == null) return
        val app = applicationContext
        Vision.worker.execute {
            val message = runCatching {
                val report = if (DiagnosticSession.enabled(app)) DiagnosticSession.report(app, room) else null
                contentResolver.openOutputStream(uri, "wt")!!.use { room.export(it, report) }
            }
                .fold({ "Exportado. Contiene fotos de tu casa." }, { "No se pudo exportar: ${it.message}" })
            runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
        }
    }

    companion object {
        private const val ROOM = "room"
        private const val EXPORT = 1
        fun intent(context: Context, room: Room): Intent = Intent(context, RoomActivity::class.java).putExtra(ROOM, room.id)
    }
}
