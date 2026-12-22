package io.arhome.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import io.arhome.finder.AlignmentTracker
import io.arhome.finder.Pointer
import io.arhome.finder.RoomLocator
import io.arhome.finder.RoomMap
import io.arhome.finder.SessionReading
import io.arhome.finder.XFeatEngine
import io.arhome.finder.distance
import java.util.UUID

class ArActivity : Activity() {
    private lateinit var room: Room
    private lateinit var mode: String
    private var item: StoredItem? = null

    private lateinit var stage: FrameLayout
    private lateinit var overlay: OverlayView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var main: Button
    private lateinit var answers: LinearLayout
    private lateinit var photo: ImageView

    private var session: Session? = null
    private var camera: ArCameraView? = null
    private var installRequested = false
    private var capture: RoomCapture? = null

    private val tracker = AlignmentTracker()
    @Volatile private var map: RoomMap? = null
    @Volatile private var locator: RoomLocator? = null
    @Volatile private var busy = false
    @Volatile private var closed = false
    /** Render thread only, except for the request itself: distances measured while the user holds still. */
    @Volatile private var saveRequested = false
    private val samples = ArrayList<Pair<Double, DoubleArray>>()
    private var sampledFrames = 0
    @Volatile private var failure: String? = null
    private var lastAttemptNs = 0L
    private var lastUiNs = 0L
    private var searchStartedNs = 0L
    private var arrived = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        mode = intent.getStringExtra(MODE)!!
        room = RoomStore(this).room(intent.getStringExtra(ROOM)!!)
        item = intent.getStringExtra(ITEM)?.let { id -> room.items().first { it.id == id } }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        stage = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        overlay = OverlayView(this).apply { label = item?.name.orEmpty() }
        stage.addView(overlay)
        val panel = column(16)
        val top = column(14).apply { background = box(0xD9101820.toInt()) }
        status = label("Abriendo la cámara…", 19f, Color.WHITE, true); top.put(status)
        detail = label("", 15f, 0xFFD5DDE3.toInt()); top.put(detail, 2)
        panel.put(top)
        panel.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        photo = ImageView(this).apply { adjustViewBounds = true; visibility = View.GONE; contentDescription = "Foto de cuando lo guardaste" }
        panel.addView(photo, LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
        answers = row().apply { visibility = View.GONE }
        answers.put(action("Sí, está aquí") { answer(true) }, weight = 1f)
        answers.addView(View(this), LinearLayout.LayoutParams(dp(10), 1))
        answers.put(action("No es aquí", false) { answer(false) }, weight = 1f)
        panel.put(answers)
        main = action("") { onMain() }; panel.put(main)
        panel.keepClearOfBars()
        stage.addView(panel)
        setContentView(stage)

        when (mode) {
            MAP -> { main.text = "Terminar"; enable(false) }
            SAVE -> { main.text = "Guardar aquí"; enable(false); overlay.crosshair = true }
            FIND -> {
                main.visibility = View.GONE
                room.thumbnail(item!!.id).takeIf { it.isFile }?.let {
                    photo.setImageBitmap(BitmapFactory.decodeFile(it.path)); photo.visibility = View.VISIBLE
                }
            }
        }
        if (mode != MAP) loadMap()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    private fun loadMap() {
        val app = applicationContext
        Vision.worker.execute {
            try {
                val loaded = RoomMap.load(room.mapFile)
                locator = RoomLocator(Vision.engine(app), loaded); map = loaded
            } catch (e: Throwable) { failure = "No se pudo abrir el mapa: ${e.message}" }
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            say("Hace falta permiso de cámara", "Actívalo en los ajustes de Android para esta app.")
        }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val current = session ?: open() ?: return
            failure = null
            current.resume()
            camera?.onResume()
        } catch (e: Exception) {
            say("No se puede usar la cámara AR", "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
        }
    }

    private fun open(): Session? {
        if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            return null
        }
        val created = Session(this)
        // XFeat is exported for 640x480, the size validated with the real room.
        val filter = CameraConfigFilter(created).setFacingDirection(CameraConfig.FacingDirection.BACK)
        created.cameraConfig = created.getSupportedCameraConfigs(filter)
            .firstOrNull { it.imageSize.width == XFeatEngine.WIDTH && it.imageSize.height == XFeatEngine.HEIGHT }
            ?: error("La cámara AR de este móvil no ofrece imágenes de 640x480")
        created.configure(created.config.apply {
            focusMode = Config.FocusMode.AUTO
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            depthMode = if (mode == SAVE && created.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) Config.DepthMode.AUTOMATIC
                else Config.DepthMode.DISABLED
        })
        session = created
        if (mode == MAP) capture = RoomCapture(room)
        camera = ArCameraView(this, created, ::onFrame) { e -> failure = "${e.javaClass.simpleName}: ${e.message.orEmpty()}" }
        stage.addView(camera, 0)
        return created
    }

    override fun onPause() {
        camera?.onPause()
        session?.pause()
        super.onPause()
    }

    override fun onDestroy() {
        closed = true
        camera?.let { stage.removeView(it) }
        session?.close()
        session = null
        super.onDestroy()
    }

    // ---- Render thread ----

    private fun onFrame(frame: Frame, width: Int, height: Int) {
        val tracking = frame.camera.trackingState == TrackingState.TRACKING
        var pointer: Pointer? = null
        if (tracking) when (mode) {
            MAP -> capture?.onFrame(frame)
            else -> {
                read(frame)
                val alignment = tracker.current
                if (alignment != null && mode == FIND) {
                    val view = FloatArray(16); val projection = FloatArray(16)
                    frame.camera.getViewMatrix(view, 0); frame.camera.getProjectionMatrix(projection, 0, .05f, 50f)
                    pointer = Pointer.of(view, projection, alignment.sessionFromMap.apply(item!!.position), width, height)
                }
                if (saveRequested) place(frame, width, height)
            }
        }
        if (frame.timestamp - lastUiNs < 33_000_000L) return
        lastUiNs = frame.timestamp
        val reason = if (tracking) null else frame.camera.trackingFailureReason
        runOnUiThread { if (!closed) render(reason, pointer) }
    }

    private fun read(frame: Frame) {
        val ready = locator ?: return
        if (searchStartedNs == 0L) searchStartedNs = frame.timestamp
        if (busy || frame.timestamp - lastAttemptNs < 250_000_000L) return
        val gray = try { frame.acquireCameraImage().use { it.luma() } } catch (_: NotYetAvailableException) { return }
        lastAttemptNs = frame.timestamp
        busy = true
        val pose = frame.camera.pose.toRigid(); val timestamp = frame.timestamp
        val k = frame.camera.imageIntrinsics.let { intrinsics(it.focalLength, it.principalPoint) }
        val app = applicationContext
        Vision.worker.execute {
            try {
                if (!closed) ready.locate(Vision.engine(app).extract(gray, XFeatEngine.WIDTH, XFeatEngine.HEIGHT), k)
                    ?.let { tracker.add(SessionReading(pose, it, timestamp)) }
            } catch (e: Throwable) {
                failure = "Error al reconocer: ${e.message}"
            } finally { busy = false }
        }
    }

    private fun place(frame: Frame, width: Int, height: Int) {
        val alignment = tracker.current
        if (alignment == null) { saveRequested = false; samples.clear(); sampledFrames = 0; return }
        val pose = frame.camera.pose.toRigid()
        val hit = frame.hitTest(width / 2f, height / 2f).firstOrNull {
            val t = it.trackable
            it.distance in 0.15f..6f && (t is DepthPoint || t is Point || (t is Plane && t.isPoseInPolygon(it.hitPose)))
        }?.hitPose?.translation?.let { t -> DoubleArray(3) { t[it].toDouble() } }
        val mapped = hit ?: run {
            // Nothing measured live: use the distance to the mapped surface behind the crosshair.
            val ray = frame.screenRay(width / 2f, height / 2f)
            val camera = alignment.mapFromSession.compose(pose)
            map?.distanceAlong(camera.t, alignment.mapFromSession.rotate(ray))?.let { d -> DoubleArray(3) { pose.t[it] + ray[it] * d } }
        }
        // One depth value can be far off on smooth furniture: measure for a moment and keep the median.
        if (mapped != null) samples += distance(mapped, pose.t) to alignment.mapFromSession.apply(mapped)
        if (++sampledFrames < SAMPLE_FRAMES) return
        val measured = samples.sortedBy { it.first }
        saveRequested = false; samples.clear(); sampledFrames = 0
        if (measured.size < SAMPLE_FRAMES / 3) {
            runOnUiThread { say("No puedo medir la distancia", "Muévete un poco de lado, apuntando al sitio, y vuelve a pulsar.") }
            return
        }
        val position = measured[measured.size / 2].second
        val picture = try { frame.acquireCameraImage().use { it.jpeg(85) } } catch (_: NotYetAvailableException) { null }
        runOnUiThread { if (!closed) askItem(position, picture) }
    }

    /** Unit ray through a screen pixel, in session coordinates. */
    private fun Frame.screenRay(x: Float, y: Float): DoubleArray {
        val image = FloatArray(2)
        transformCoordinates2d(com.google.ar.core.Coordinates2d.VIEW, floatArrayOf(x, y),
            com.google.ar.core.Coordinates2d.IMAGE_PIXELS, image)
        val k = camera.imageIntrinsics
        val r = camera.pose.toRigid().rotate(doubleArrayOf(((image[0] - k.principalPoint[0]) / k.focalLength[0]).toDouble(),
            (-(image[1] - k.principalPoint[1]) / k.focalLength[1]).toDouble(), -1.0))
        val n = Math.sqrt(r.sumOf { it * it })
        return DoubleArray(3) { r[it] / n }
    }

    // ---- UI thread ----

    private fun say(title: String, text: String) { status.text = title; detail.text = text; holdMessageUntil = System.currentTimeMillis() + 3500 }
    private var holdMessageUntil = 0L

    private fun enable(on: Boolean) { main.isEnabled = on; main.alpha = if (on) 1f else .45f }

    private fun render(reason: TrackingFailureReason?, pointer: Pointer?) {
        overlay.pointer = pointer
        capture?.let { overlay.coverage = it.coverage; overlay.heading = it.heading }
        overlay.invalidate()
        val alignment = tracker.current
        when (mode) {
            MAP -> enable((capture?.count ?: 0) >= RoomCapture.MIN_PHOTOS)
            SAVE -> enable(alignment != null && reason == null)
        }
        if (pointer?.arrived == true && !arrived) {
            arrived = true
            overlay.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            answers.visibility = View.VISIBLE
        }
        if (System.currentTimeMillis() < holdMessageUntil) return
        val problem = failure
        val (title, text) = when {
            problem != null -> "Algo ha fallado" to problem
            reason != null -> when (reason) {
                TrackingFailureReason.INSUFFICIENT_LIGHT -> "Falta luz" to "Enciende una luz para poder ubicarme."
                TrackingFailureReason.EXCESSIVE_MOTION -> "Demasiado rápido" to "Mueve el móvil más despacio."
                TrackingFailureReason.INSUFFICIENT_FEATURES -> "Veo muy poco" to "Apunta a una zona con objetos, no a una pared lisa."
                TrackingFailureReason.CAMERA_UNAVAILABLE -> "Cámara ocupada" to "Cierra otras apps que la estén usando."
                else -> "Preparando la cámara…" to "Mueve el móvil despacio de lado."
            }
            mode == MAP -> capture?.let { c ->
                c.guidance to "${c.count} fotos. Verde: bien. Ámbar: falta un pasito de lado. El punto blanco es hacia donde miras."
            } ?: ("" to "")
            locator == null -> "Abriendo el mapa…" to ""
            alignment == null -> "Buscando dónde estás…" to
                "Mira despacio la habitación. ${tracker.viewpoints} vistas reconocidas; hacen falta ${AlignmentTracker.MIN_SUPPORT} que coincidan."
            mode == SAVE -> "Ubicado" to "Pon la cruz justo donde está el objeto y pulsa el botón."
            pointer?.arrived == true -> "Aquí: ${item!!.name}" to item!!.note.ifEmpty { "¿Está donde señalo?" }
            pointer?.onScreen == true -> "Lo tienes delante" to "Acércate al círculo."
            else -> "Sigue la flecha" to item!!.note
        }
        status.text = title; detail.text = text
        detail.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun onMain() {
        when (mode) {
            SAVE -> { say("Midiendo…", "Mantén la cruz sobre el sitio."); saveRequested = true }
            MAP -> try {
                val done = capture ?: return
                // Stop the render thread first so no photo is written while the manifest is closed.
                camera?.onPause(); session?.pause()
                done.finish()
                startActivity(RoomActivity.intent(this, room)); finish()
            } catch (e: Exception) {
                say("No se pudo terminar", e.message.orEmpty())
                session?.resume(); camera?.onResume()
            }
        }
    }

    private fun askItem(position: DoubleArray, picture: ByteArray?) {
        val name = field("Qué es"); val note = field("Detalle, por ejemplo: cajón de en medio")
        AlertDialog.Builder(this).setTitle("Guardar aquí").setView(column(20).apply { put(name); put(note, 8) })
            .setPositiveButton("Guardar") { _, _ ->
                val saved = StoredItem(UUID.randomUUID().toString(), name.text.toString().trim().ifEmpty { "Objeto" },
                    note.text.toString().trim(), position, System.currentTimeMillis())
                try {
                    room.save(room.items() + saved)
                    picture?.let { savePicture(saved, it) }
                    say("Guardado: ${saved.name}", "Puedes guardar otro o volver atrás.")
                } catch (e: Exception) { say("No se pudo guardar", e.message.orEmpty()) }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun savePicture(saved: StoredItem, jpeg: ByteArray) {
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        val upright = android.graphics.Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
            android.graphics.Matrix().apply { postRotate(90f) }, true)
        room.thumbnail(saved.id).outputStream().use { upright.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }
    }

    private fun answer(success: Boolean) {
        val now = lastUiNs
        room.add(Trial(item!!.id, success, (now - searchStartedNs) / 1e9, System.currentTimeMillis()))
        finish()
    }

    companion object {
        const val MAP = "map"
        const val SAVE = "save"
        const val FIND = "find"
        private const val SAMPLE_FRAMES = 24
        private const val MODE = "mode"
        private const val ROOM = "room"
        private const val ITEM = "item"
        fun intent(context: Context, mode: String, room: Room, itemId: String? = null): Intent =
            Intent(context, ArActivity::class.java).putExtra(MODE, mode).putExtra(ROOM, room.id).putExtra(ITEM, itemId)
    }
}
