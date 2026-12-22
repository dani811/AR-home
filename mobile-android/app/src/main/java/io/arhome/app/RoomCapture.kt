package io.arhome.app

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import io.arhome.finder.Coverage
import io.arhome.finder.HeadingGuard
import io.arhome.finder.Intrinsics
import io.arhome.finder.LiveLinker
import io.arhome.finder.RigidPose
import io.arhome.finder.RoomMapBuilder
import io.arhome.finder.XFeatEngine
import io.arhome.finder.distance
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.TreeMap
import org.json.JSONArray
import org.json.JSONObject

/** The end of the last good stretch, shown over the camera so the user knows where to continue. */
class Guide(val photo: File, val pose: RigidPose, val k: Intrinsics, val view: Motion.View?)

/** How the live view compares with the [Guide] while searching. [dx],[dy] in camera image pixels. */
class Fit(val value: Double, val dx: Double, val dy: Double, val enough: Boolean)

/**
 * Takes a photo only when the phone is steady and the view is new, and checks at once that it joins the previous
 * ones. Two photos in a row that do not are thrown away and the user is sent back to the last good stretch.
 * Methods run on the render thread unless they say otherwise.
 */
class RoomCapture(private val context: Context, private val room: Room, private val diagnostic: DiagnosticSession? = null,
    private val motion: Motion? = null) {
    private val images = File(room.capture, "images").apply { check(mkdirs() || isDirectory) }
    private val startedAt = Instant.now().toString()

    // Worker thread only.
    private var linker: LiveLinker? = null
    private val alone = ArrayList<RoomMapBuilder.Photo>()
    private val views = HashMap<String, Motion.View>()

    // Shared, always under the lock.
    private val lock = Any()
    private val keyframes = TreeMap<String, JSONObject>()
    private var seen = Coverage()
    private var pending = 0

    private var number = 0
    private var last: RigidPose? = null
    private var previous: Pair<RigidPose, Long>? = null
    private var blurred = 0
    private var lostSinceNs = 0L
    private var lastProbeNs = 0L
    @Volatile private var probing = false
    @Volatile private var takeNow = false
    @Volatile private var yawOffset = 0.0
    /** Turn undone after ARCore jumped, until a photo proves where the new stretch goes. */
    @Volatile private var jumped = 0.0
    private val guard = HeadingGuard()

    @Volatile var count = 0
        private set
    @Volatile var guidance = START
        private set
    @Volatile var coverage = seen.state()
        private set
    /** Camera direction, so the user can see where the gaps are. */
    @Volatile var heading: Pair<Double, Double>? = null
        private set
    @Volatile var guide: Guide? = null
        private set
    /** The view must go back to the [guide] before more photos are taken. */
    @Volatile var searching = false
        private set
    @Volatile var fit: Fit? = null
        private set
    /** Turn from the current view to the [guide], degrees to the right and up. Works without seeing anything. */
    @Volatile var turnToGuide: Pair<Double, Double>? = null
        private set
    /** Box to do next. */
    @Volatile var target: Coverage.Cell? = null
        private set
    /** Views tying a new stretch to the previous ones, or null when there is nothing left to tie. */
    @Volatile var ties: Int? = null
        private set
    val finished get() = count >= MAX_PHOTOS

    fun onFrame(frame: Frame) {
        val tracking = frame.camera.trackingState == TrackingState.TRACKING
        val gyro = motion?.at(frame.timestamp)
        if (gyro != null) follow(frame, gyro, tracking)
        if (!tracking) {
            previous = null
            if (count == 0) return
            if (lostSinceNs == 0L) lostSinceNs = frame.timestamp
            if (frame.timestamp - lostSinceNs > LOST_NS) search("tracking")
        } else lostSinceNs = 0L
        if (searching && !takeNow) probe(frame, tracking)
        if (tracking) capture(frame)
    }

    /** Uses the gyroscope to notice ARCore jumps and to keep knowing where the user looks when ARCore is lost. */
    private fun follow(frame: Frame, gyro: Motion.View, tracking: Boolean) {
        // Looking straight up or down there is no heading to compare.
        if (tracking && kotlin.math.abs(gyro.pitch) < 65) {
            val yaw = Coverage.direction(frame.camera.pose.toRigid()).first
            guard.add(frame.timestamp, yaw, gyro.yaw)?.let { turn ->
                diagnostic?.log("jump", "degrees" to Math.toDegrees(turn), "photos" to count)
                if (count > 0) {
                    jumped = LiveLinker.wrap(jumped + turn)
                    // Now is when this view still shares most with the last photo.
                    if (!searching) takeNow = true
                }
            }
        }
        if (!tracking) guard.offset?.let { heading = LiveLinker.wrap(gyro.yaw + it + yawOffset + jumped) to gyro.pitch }
        turnToGuide = guide?.view?.let { Math.toDegrees(Coverage.turn(gyro.yaw, it.yaw)) to it.pitch - gyro.pitch }
    }

    private fun search(reason: String) {
        if (searching || guide == null) return
        diagnostic?.log("search", "reason" to reason, "guide" to guide?.photo?.name)
        fit = null; takeNow = false; searching = true
        guidance = "Vuelve aquí: haz coincidir la imagen"
    }

    /** Compares the live view with what is already photographed, without keeping it. */
    private fun probe(frame: Frame, tracking: Boolean) {
        if (probing || frame.timestamp - lastProbeNs < PROBE_NS) return
        val gray = try { frame.acquireCameraImage().use { it.luma() } } catch (_: NotYetAvailableException) { return }
        lastProbeNs = frame.timestamp
        probing = true
        val pose = frame.camera.pose.toRigid(); val k = calibration(frame)
        Vision.worker.execute {
            try {
                val found = linker?.find(RoomMapBuilder.Photo("probe", pose, k, extract(gray)))
                val enough = found != null && found.inliers >= ENOUGH_TO_JOIN
                fit = found?.let { Fit(LiveLinker.fit(it), it.dx, it.dy, enough) }
                diagnostic?.log("probe", "tracking" to tracking, "photo" to found?.known?.photo?.id, "inliers" to found?.inliers,
                    "fit" to found?.let(LiveLinker::fit), "yawOffset" to found?.yawOffset)
                if (enough && tracking) takeNow = true
            } catch (e: Throwable) {
                diagnostic?.log("error", "stack" to e.stackTraceToString().take(6000))
            } finally { probing = false }
        }
    }

    private fun capture(frame: Frame) {
        if (finished) { guidance = "Ya hay $MAX_PHOTOS fotos. Pulsa Terminar."; return }
        val pose = frame.camera.pose.toRigid()
        val straight = LiveLinker.turn(yawOffset + jumped).compose(pose)
        heading = Coverage.direction(straight).also { target = coverage.target(it.first) }
        val before = previous
        previous = pose to frame.timestamp
        if (before == null || (searching && !takeNow)) return
        val seconds = (frame.timestamp - before.second) / 1e9
        if (seconds <= 0 || seconds > 0.5) return
        val turnRate = Math.toRadians(before.first.angleDegreesTo(pose)) / seconds
        val speed = distance(before.first.t, pose.t) / seconds

        val moved = last?.let { distance(it.t, pose.t) } ?: Double.MAX_VALUE
        val turned = last?.angleDegreesTo(pose) ?: Double.MAX_VALUE
        val tying = ties != null
        if (!takeNow && moved < (if (tying) 0.06 else NEW_VIEW_METERS) && turned < (if (tying) 6.0 else NEW_VIEW_DEGREES)) {
            if (count > 0) guidance = if (turnRate > FAST_TURN) "Más despacio" else advice(straight)
            return
        }
        // Motion blur in pixels at one metre: how far the scene slides while the shutter is open.
        val exposure = exposureSeconds(frame)
        val blur = (turnRate + speed) * frame.camera.imageIntrinsics.focalLength[0] * exposure
        if (blur > MAX_BLUR_PX) {
            blurred++
            guidance = if (!takeNow && turned > LOST_OVERLAP_DEGREES) "Vas muy rápido: vuelve al marco de la última foto" else "Quieto un instante…"
            return
        }
        if (synchronized(lock) { pending } >= MAX_PENDING) { guidance = "Un momento, comprobando…"; return }
        try {
            frame.acquireCameraImage().use { image ->
                diagnostic?.log("photo", "id" to number, "blurPx" to blur, "exposureMs" to exposure * 1000,
                    "moved" to moved.takeIf { it < 1e6 }, "turned" to turned.takeIf { it < 1e6 }, "framesTooFast" to blurred,
                    "forced" to takeNow, "lap" to Coverage.lapOf(Coverage.direction(straight).second).name)
                save(image, frame, pose)
            }
        } catch (_: NotYetAvailableException) { return }
        takeNow = false; blurred = 0
        guidance = advice(straight)
    }

    private fun save(image: Image, frame: Frame, pose: RigidPose) {
        val id = "%05d".format(number++)
        val file = File(images, "$id.jpg").apply { writeBytes(image.jpeg(92)) }
        val gray = image.luma()
        val i = frame.camera.imageIntrinsics; val p = frame.camera.pose; val k = calibration(frame)
        val json = JSONObject().put("id", id).put("image", "images/$id.jpg").put("timestampNs", image.timestamp)
            .put("frameTimestampNs", frame.timestamp)
            .put("poseTranslationMeters", JSONArray(p.translation.toList()))
            .put("poseRotationQuaternion", JSONArray(p.rotationQuaternion.toList()))
            .put("intrinsics", JSONObject().put("focalLengthPixels", JSONArray(i.focalLength.toList()))
                .put("principalPointPixels", JSONArray(i.principalPoint.toList()))
                .put("imageDimensionsPixels", JSONArray(i.imageDimensions.toList())))
        last = pose
        val view = motion?.at(frame.timestamp)
        synchronized(lock) { pending++ }
        Vision.worker.execute {
            try { view?.let { views[id] = it }; check(id, file, json, pose, k, gray) } catch (e: Throwable) {
                // A failed check must not lose the photo: the final processing looks at it again.
                diagnostic?.log("error", "stack" to e.stackTraceToString().take(6000))
                keep(id, json, pose, 0)
            } finally { synchronized(lock) { pending-- } }
        }
    }

    // ---- Worker thread ----

    private fun extract(gray: ByteArray) = Vision.engine(context).extract(gray, XFeatEngine.WIDTH, XFeatEngine.HEIGHT)

    private fun check(id: String, file: File, json: JSONObject, pose: RigidPose, k: Intrinsics, gray: ByteArray) {
        val live = linker ?: LiveLinker(Vision.engine(context)).also { linker = it }
        val photo = RoomMapBuilder.Photo(id, pose, k, extract(gray))
        val link = live.add(photo)
        diagnostic?.log("link", "id" to id, "result" to link, "piece" to live.piece, "ties" to live.bridges,
            "features" to photo.features.count, "yawOffset" to live.yawOffset)
        if (link == LiveLinker.Link.ALONE) {
            alone += photo
            if (alone.size < MAX_ALONE) { keep(id, json, null, live.piece); return }
            // Not part of anything: throw them away and go back to the last good stretch.
            synchronized(lock) { alone.forEach { keyframes.remove(it.id) }; count = keyframes.size }
            alone.forEach { File(images, "${it.id}.jpg").delete() }
            alone.clear()
            if (live.size < 3) restart() else {
                live.landmark()?.photo?.let { guide = Guide(File(images, "${it.id}.jpg"), it.mapFromCamera, it.k, views[it.id]) }
                search("photos")
            }
            return
        }
        alone.clear()
        yawOffset = live.yawOffset; jumped = 0.0
        keep(id, json, pose, live.piece)
        guide = Guide(file, pose, k, views[id])
        val column = Coverage.column(Coverage.direction(LiveLinker.turn(yawOffset).compose(pose)).first)
        val tied = live.ties(photo, coverage.tied[column])
        synchronized(lock) { tied.forEach { seen.tie(id, it) }; coverage = seen.state() }
        diagnostic?.log("ties", "id" to id, "to" to tied)
        ties = if (live.joined) null else live.bridges
        if (searching) diagnostic?.log("found", "id" to id)
        searching = false; fit = null
    }

    /** [pose] null when the photo has not proved its place, so it does not turn the ring green. */
    private fun keep(id: String, json: JSONObject, pose: RigidPose?, piece: Int) = synchronized(lock) {
        keyframes[id] = json.put("piece", piece)
        count = keyframes.size
        if (pose != null) { seen.add(id, LiveLinker.turn(yawOffset).compose(pose)); coverage = seen.state() }
    }

    /** The first photos had nothing to hold on to. */
    private fun restart() = synchronized(lock) {
        keyframes.keys.forEach { File(images, "$it.jpg").delete() }
        keyframes.clear(); count = 0; linker = null; seen = Coverage(); coverage = seen.state(); guide = null
        guidance = "Aquí hay poco detalle. Empieza apuntando a muebles u objetos"
    }

    // ---- Any thread ----

    /** The user prefers to go on elsewhere; processing will still try to place what follows. */
    fun continueLoose() = Vision.worker.execute {
        diagnostic?.log("loose")
        linker?.startLoose()
        alone.clear(); ties = null; searching = false; fit = null; guide = null
    }

    private fun advice(pose: RigidPose): String {
        ties?.let { return "Quédate por aquí: uniendo ${it.coerceAtMost(LiveLinker.BRIDGES_NEEDED)} de ${LiveLinker.BRIDGES_NEEDED}" }
        val now = coverage
        val next = now.next ?: return "Completo. Pulsa Terminar"
        val (yaw, pitch) = Coverage.direction(pose)
        val looking = Coverage.lapOf(pitch)
        val box = now.boxes[looking]?.get(Coverage.column(yaw))
        val away = now.target(yaw)?.let { Math.toDegrees(Coverage.turn(yaw, Coverage.center(it.column))) } ?: 0.0
        return when {
            box == Coverage.Box.FLAT -> "Da un pasito de lado mirando lo mismo"
            looking == Coverage.Lap.DOWN && box == Coverage.Box.LOOSE -> "Sube despacio el móvil para unirlo con lo de arriba"
            looking != next && next == Coverage.Lap.FRONT -> "Fila de arriba: mira al frente"
            looking != next -> "Fila de abajo: inclina el móvil hacia el suelo"
            kotlin.math.abs(away) > 25 -> "Falta un recuadro a la ${if (away > 0) "derecha" else "izquierda"}"
            else -> "Bien. Sigue despacio, sin perder el marco"
        }
    }

    private fun calibration(frame: Frame) = frame.camera.imageIntrinsics.let { intrinsics(it.focalLength, it.principalPoint) }

    private fun exposureSeconds(frame: Frame): Double = try {
        frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) / 1e9
    } catch (_: Exception) { 1.0 / 40 }

    /** Waits for the checks in progress. [done] runs on the worker with null or the error. */
    fun finish(done: (Throwable?) -> Unit) = Vision.worker.execute {
        done(runCatching {
            val list = synchronized(lock) { keyframes.values.toList() }
            check(list.size >= MIN_PHOTOS) { "Faltan fotos: hay ${list.size} y hacen falta $MIN_PHOTOS." }
            val manifest = JSONObject().put("schemaVersion", 1).put("sessionId", "room-${room.id}")
                .put("startedAt", startedAt).put("completedAt", Instant.now().toString())
                .put("coordinateFrame", "ARCORE_SESSION_LOCAL").put("keyframes", JSONArray(list))
            File(room.capture, "manifest.json").writeText(manifest.toString())
        }.exceptionOrNull())
    }

    companion object {
        const val MIN_PHOTOS = 20
        const val MAX_PHOTOS = 160
        private const val START = "Fila de arriba: mira al frente y muévete despacio de lado"
        private const val NEW_VIEW_METERS = 0.12
        private const val NEW_VIEW_DEGREES = 11.0
        private const val LOST_OVERLAP_DEGREES = 28.0
        private const val MAX_BLUR_PX = 4.0
        private const val FAST_TURN = 0.7
        private const val MAX_PENDING = 3
        private const val MAX_ALONE = 2
        private const val ENOUGH_TO_JOIN = 60
        private const val LOST_NS = 600_000_000L
        private const val PROBE_NS = 300_000_000L
    }
}

fun Image.jpeg(quality: Int): ByteArray {
    val nv21 = ByteArray(width * height * 3 / 2)
    luma().copyInto(nv21)
    val u = planes[1]; val v = planes[2]; val ub = u.buffer; val vb = v.buffer
    var n = width * height
    for (y in 0 until height / 2) for (x in 0 until width / 2) {
        nv21[n++] = vb.get(y * v.rowStride + x * v.pixelStride)
        nv21[n++] = ub.get(y * u.rowStride + x * u.pixelStride)
    }
    return ByteArrayOutputStream().also {
        YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), quality, it)
    }.toByteArray()
}
