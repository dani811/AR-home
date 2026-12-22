package io.arhome.app

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.ImageMetadata
import com.google.ar.core.exceptions.NotYetAvailableException
import io.arhome.finder.Coverage
import io.arhome.finder.RigidPose
import io.arhome.finder.distance
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

/** Takes a photo only when the phone is steady and the view is new. */
class RoomCapture(private val room: Room, private val diagnostic: DiagnosticSession? = null) {
    private val images = File(room.capture, "images").apply { check(mkdirs() || isDirectory) }
    private val seen = Coverage()
    private var last: RigidPose? = null
    private val keyframes = JSONArray()
    private val startedAt = Instant.now().toString()
    private var previous: Pair<RigidPose, Long>? = null
    private var blurred = 0

    @Volatile var count = 0
        private set
    @Volatile var guidance = "Vuelta 1 de 3: mira al frente y muévete despacio de lado"
        private set
    @Volatile var coverage = seen.state()
        private set
    /** Camera direction, so the user can see where the gaps are. */
    @Volatile var heading: Pair<Double, Double>? = null
        private set
    val finished get() = count >= MAX_PHOTOS

    fun onFrame(frame: Frame) {
        if (finished) { guidance = "Ya hay $MAX_PHOTOS fotos. Pulsa Terminar."; return }
        val pose = frame.camera.pose.toRigid()
        heading = Coverage.direction(pose)
        val before = previous
        previous = pose to frame.timestamp
        if (before == null) return
        val seconds = (frame.timestamp - before.second) / 1e9
        if (seconds <= 0 || seconds > 0.5) return
        val turnRate = Math.toRadians(before.first.angleDegreesTo(pose)) / seconds
        val speed = distance(before.first.t, pose.t) / seconds

        val moved = last?.let { distance(it.t, pose.t) } ?: Double.MAX_VALUE
        val turned = last?.angleDegreesTo(pose) ?: Double.MAX_VALUE
        if (moved < NEW_VIEW_METERS && turned < NEW_VIEW_DEGREES) {
            if (count > 0) guidance = if (turnRate > FAST_TURN) "Más despacio" else advice(pose)
            return
        }
        // Motion blur in pixels at one metre: how far the scene slides while the shutter is open.
        val blur = (turnRate + speed) * frame.camera.imageIntrinsics.focalLength[0] * exposureSeconds(frame)
        if (blur > MAX_BLUR_PX) {
            blurred++
            guidance = if (turned > LOST_OVERLAP_DEGREES) "Vas muy rápido: vuelve un poco atrás y para" else "Quieto un instante…"
            return
        }
        try {
            frame.acquireCameraImage().use { save(it, frame, pose) }
            diagnostic?.log("photo", "id" to count - 1, "blurPx" to blur, "exposureMs" to exposureSeconds(frame) * 1000,
                "moved" to if (count > 1) moved else null, "turned" to if (count > 1) turned else null,
                "framesTooFast" to blurred, "grade" to seen.grade(pose), "lap" to Coverage.lapOf(Coverage.direction(pose).second).name,
                "done" to Coverage.Lap.entries.map { coverage.fraction(it) })
            blurred = 0
        } catch (_: NotYetAvailableException) { return }
        guidance = advice(pose)
    }

    private fun save(image: Image, frame: Frame, pose: RigidPose) {
        val id = "%05d".format(count)
        File(images, "$id.jpg").writeBytes(image.jpeg(92))
        val k = frame.camera.imageIntrinsics; val p = frame.camera.pose
        keyframes.put(JSONObject().put("id", id).put("image", "images/$id.jpg").put("timestampNs", image.timestamp)
            .put("frameTimestampNs", frame.timestamp)
            .put("poseTranslationMeters", JSONArray(p.translation.toList()))
            .put("poseRotationQuaternion", JSONArray(p.rotationQuaternion.toList()))
            .put("intrinsics", JSONObject().put("focalLengthPixels", JSONArray(k.focalLength.toList()))
                .put("principalPointPixels", JSONArray(k.principalPoint.toList()))
                .put("imageDimensionsPixels", JSONArray(k.imageDimensions.toList()))))
        seen.add(pose)
        last = pose
        count++
        coverage = seen.state()
    }

    private fun advice(pose: RigidPose): String {
        val next = coverage.next ?: return "Completo. Pulsa Terminar"
        val looking = Coverage.lapOf(Coverage.direction(pose).second)
        return when {
            looking != next && next == Coverage.Lap.FRONT -> "Vuelta 1 de 3: mira al frente"
            looking != next && next == Coverage.Lap.DOWN -> "Vuelta 2 de 3: inclina el móvil hacia abajo"
            looking != next -> "Vuelta 3 de 3: inclina el móvil hacia arriba"
            seen.grade(pose) == 1 -> "Da un pasito de lado mirando lo mismo"
            else -> "Bien. Sigue girando despacio"
        }
    }

    private fun exposureSeconds(frame: Frame): Double = try {
        frame.imageMetadata.getLong(ImageMetadata.SENSOR_EXPOSURE_TIME) / 1e9
    } catch (_: Exception) { 1.0 / 40 }

    fun finish() {
        check(count >= MIN_PHOTOS) { "Faltan fotos" }
        val manifest = JSONObject().put("schemaVersion", 1).put("sessionId", "room-${room.id}")
            .put("startedAt", startedAt).put("completedAt", Instant.now().toString())
            .put("coordinateFrame", "ARCORE_SESSION_LOCAL").put("keyframes", keyframes)
        File(room.capture, "manifest.json").writeText(manifest.toString())
    }

    companion object {
        const val MIN_PHOTOS = 20
        const val MAX_PHOTOS = 160
        private const val NEW_VIEW_METERS = 0.12
        private const val NEW_VIEW_DEGREES = 11.0
        private const val LOST_OVERLAP_DEGREES = 28.0
        private const val MAX_BLUR_PX = 4.0
        private const val FAST_TURN = 0.7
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
