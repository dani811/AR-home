package io.arhome.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import io.arhome.localizer.capture.MapCaptureActivity
import java.util.concurrent.Executors

class HomeActivity : Activity() {
    private lateinit var store: RoomStore
    private lateinit var list: LinearLayout

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        store = RoomStore(this)
        val root = column(20)
        root.put(label("AR Home", 28f, bold = true))
        root.put(label("Guarda dónde dejas las cosas y vuelve a encontrarlas.", 16f, MUTED), 4)
        list = column()
        root.put(list, 16)
        root.put(action("Mapear una habitación") { askName("Nueva habitación") { name ->
            val room = store.newRoom(name)
            startActivity(if (TutorialActivity.seen(this)) ArActivity.intent(this, ArActivity.MAP, room) else TutorialActivity.intent(this, room))
        } }, 20)
        root.put(action("Cómo se mapea", false) { startActivity(TutorialActivity.intent(this)) }, 10)
        root.put(action("Importar un mapa (ZIP)", false) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT)
        }, 10)
        val video = column().apply { visibility = if (DiagnosticSession.enabled(this@HomeActivity)) View.VISIBLE else View.GONE }
        video.put(CheckBox(this).apply {
            text = "Grabar también vídeo y sensores"; textSize = 17f; setTextColor(INK); minHeight = dp(48)
            isChecked = DiagnosticSession.recording(context)
            setOnCheckedChangeListener { _, on -> DiagnosticSession.record(context, on) }
        }, 4)
        video.put(label("Graba tu casa entera mientras mapeas, sin sonido, y ocupa bastante. Sirve para repetir tu recorrido en un ordenador y ver qué falló.", 14f, MUTED))
        root.put(CheckBox(this).apply {
            text = "Modo diagnóstico"; textSize = 17f; setTextColor(INK); minHeight = dp(48)
            isChecked = DiagnosticSession.enabled(context)
            setOnCheckedChangeListener { _, on -> DiagnosticSession.enable(context, on); video.visibility = if (on) View.VISIBLE else View.GONE }
        }, 20)
        root.put(label("Apunta lo que hace la app y las imágenes que ve al buscar. Se queda en el móvil y solo sale cuando exportas el mapa.", 14f, MUTED))
        root.put(video)
        root.put(label("Localizador anterior (ORB)", 14f, MUTED).apply {
            setPadding(0, dp(14), 0, dp(14)); setOnClickListener { startActivity(Intent(this@HomeActivity, MapCaptureActivity::class.java)) }
        }, 12)
        setContentView(ScrollView(this).apply { setBackgroundColor(PAPER); addView(root); keepClearOfBars() })
        lightBars()
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        list.removeAllViews()
        // A capture that was abandoned has no manifest and nothing worth keeping.
        val (ready, abandoned) = store.rooms().partition { it.hasCapture }
        abandoned.forEach(store::delete)
        if (ready.isEmpty()) list.put(label("Todavía no hay habitaciones. Empieza mapeando una.", 16f, MUTED))
        for (room in ready) {
            val card = column(16).apply {
                background = box(0xFFFFFFFF.toInt())
                setOnClickListener { startActivity(RoomActivity.intent(this@HomeActivity, room)) }
            }
            card.put(label(room.name, 19f, bold = true))
            val count = room.items().size
            card.put(label(if (room.hasMap) (if (count == 1) "1 objeto guardado" else "$count objetos guardados") else "Pendiente de procesar", 15f, MUTED), 2)
            list.put(card, 10)
        }
    }

    private fun askName(title: String, done: (String) -> Unit) {
        val input = field("Por ejemplo, Despacho")
        AlertDialog.Builder(this).setTitle(title).setView(column(20).apply { put(input) })
            .setPositiveButton("Seguir") { _, _ -> done(input.text.toString().trim().ifEmpty { "Habitación" }) }
            .setNegativeButton("Cancelar", null).show()
    }

    @Deprecated("Platform document picker")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data
        if (request != IMPORT || result != RESULT_OK || uri == null) return
        askName("Nombre del mapa importado") { name ->
            Toast.makeText(this, "Importando…", Toast.LENGTH_SHORT).show()
            io.execute {
                val outcome = runCatching { contentResolver.openInputStream(uri)!!.use { store.import(name, it) } }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    outcome.onSuccess { startActivity(RoomActivity.intent(this, it)) }
                        .onFailure { Toast.makeText(this, "No se pudo importar: ${it.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }
    }

    companion object {
        private const val IMPORT = 1
        private val io = Executors.newSingleThreadExecutor()
    }
}
